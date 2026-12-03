package com.jarvis.assistant.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.databinding.ActivityWakeWordTestBinding
import com.jarvis.assistant.util.ThemeManager
import com.jarvis.assistant.wake.WakeCallRecordingStore
import com.jarvis.assistant.wake.WakeStartReason
import com.jarvis.assistant.wake.WakeWordRuntimeController
import com.jarvis.assistant.wake.WakeWordRuntimeSnapshot
import com.jarvis.assistant.wake.WakeWordRuntimeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class WakeWordTestActivity : AppCompatActivity() {

    private lateinit var binding: ActivityWakeWordTestBinding
    private val preferences by lazy { JarvisApp.instance.preferences }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeManager.applyTheme(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityWakeWordTestBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ThemeManager.applyDynamicBackground(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.topBar.updatePadding(top = sysBars.top + dp(10))
            v.updatePadding(left = sysBars.left, right = sysBars.right, bottom = sysBars.bottom)
            insets
        }

        setupListeners()
        syncRetentionChips()
        observeRuntimeSnapshot()
        WakeWordRuntimeController.refreshStatus(this)
    }

    private fun setupListeners() {
        binding.btnBack.setOnClickListener { finish() }

        binding.btnRefreshTelemetry.setOnClickListener {
            WakeWordRuntimeController.refreshStatus(this)
            Toast.makeText(this, "Telemetry refreshed", Toast.LENGTH_SHORT).show()
        }

        binding.btnRearmListener.setOnClickListener {
            preferences.continueListeningWhenUiClosed = true
            preferences.wakeWordDesiredActive = true
            WakeWordRuntimeController.ensureBackgroundWakeWordRunning(
                this,
                WakeStartReason.USER_TOGGLE.wireName
            )
            Toast.makeText(this, "Starting / re-arming offline wake listener...", Toast.LENGTH_SHORT).show()
        }

        binding.chipGroupRetention.setOnCheckedStateChangeListener { _, checkedIds ->
            val checkedId = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val days = when (checkedId) {
                R.id.chipRetention1d -> 1
                R.id.chipRetention3d -> 3
                R.id.chipRetention7d -> 7
                R.id.chipRetention14d -> 14
                R.id.chipRetention30d -> 30
                else -> 7
            }
            preferences.wakeRecordingRetentionDays = days
            binding.tvRetentionSubtitle.text = "Auto-delete diagnostic WAV clips older than $days day(s)"
        }

        binding.btnPruneNow.setOnClickListener {
            val days = preferences.wakeRecordingRetentionDays
            lifecycleScope.launch {
                val removed = withContext(Dispatchers.IO) {
                    WakeCallRecordingStore.pruneOlderThanDays(this@WakeWordTestActivity, days)
                }
                Toast.makeText(
                    this@WakeWordTestActivity,
                    "Pruned $removed recording(s) older than $days day(s)",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        binding.btnCopyDiagnosticLog.setOnClickListener {
            WakeWordRuntimeController.refreshStatus(this)
            val report = WakeWordRuntimeController.buildDiagnosticsReport()
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("JARVIS Wake Diagnostics", report))
            Toast.makeText(this, "Full wake diagnostic report copied", Toast.LENGTH_SHORT).show()
        }
    }

    private fun syncRetentionChips() {
        val days = preferences.wakeRecordingRetentionDays
        val chipId = when {
            days <= 1 -> R.id.chipRetention1d
            days <= 3 -> R.id.chipRetention3d
            days <= 7 -> R.id.chipRetention7d
            days <= 14 -> R.id.chipRetention14d
            else -> R.id.chipRetention30d
        }
        binding.chipGroupRetention.check(chipId)
        binding.tvRetentionSubtitle.text = "Auto-delete diagnostic WAV clips older than $days day(s)"
    }

    private fun observeRuntimeSnapshot() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                WakeWordRuntimeController.runtimeSnapshot.collect { snap ->
                    renderSnapshot(snap)
                }
            }
        }
    }

    private fun renderSnapshot(snap: WakeWordRuntimeSnapshot) {
        binding.tvRuntimeStateBadge.text = snap.state.label.uppercase(Locale.US)
        val badgeColor = when {
            snap.state == WakeWordRuntimeState.LISTENING -> Color.parseColor("#10B981")
            snap.state.isBlockedState() || snap.state == WakeWordRuntimeState.ERROR -> Color.parseColor("#EF4444")
            snap.state.isPausedState() || snap.state == WakeWordRuntimeState.MODEL_NOT_DOWNLOADED -> Color.parseColor("#F59E0B")
            else -> ContextCompat.getColor(this, R.color.accent_sapphire)
        }
        binding.tvRuntimeStateBadge.setTextColor(badgeColor)

        binding.tvRuntimeStatusDetail.text = buildString {
            append(snap.statusDetail)
            if (snap.lastStartReason.isNotBlank()) {
                append(" (reason: ")
                append(snap.lastStartReason)
                append(")")
            }
        }

        // Live RMS bar (0.00..0.15 typical speech range mapped to 0..100%)
        val rmsPercent = ((snap.liveRmsLevel / 0.12f) * 100f).toInt().coerceIn(0, 100)
        binding.progressLiveRms.progress = rmsPercent
        binding.tvLiveRmsValue.text = String.format(Locale.US, "%.4f", snap.liveRmsLevel)

        binding.tvPartialTranscript.text = if (snap.lastPartialText.isNotBlank()) {
            "Live Partial Transcript: \"${snap.lastPartialText}\""
        } else {
            "Live Transcript: (listening for \"Jarvis\" or \"জারবেস\")"
        }

        if (!snap.lastDetectedPhrase.isNullOrBlank() && snap.lastDetectionTimestampMs > 0L) {
            val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
                .format(Date(snap.lastDetectionTimestampMs))
            binding.tvLastWakeMatch.text = String.format(
                Locale.US,
                "Last Trigger: \"%s\" (conf=%.2f) at %s",
                snap.lastDetectedPhrase,
                snap.lastDetectionConfidence,
                timeStr
            )
        } else {
            binding.tvLastWakeMatch.text = "Last Trigger: None yet in this session"
        }

        // Lexicon & Bengali validation status
        if (snap.bengaliWakeSupported) {
            binding.tvBengaliSupportBadge.text = "BN + EN READY"
            binding.tvBengaliSupportBadge.setTextColor(Color.parseColor("#10B981"))
        } else {
            binding.tvBengaliSupportBadge.text = if (snap.modelReady) "EN / BANGLISH" else "NO MODEL"
            binding.tvBengaliSupportBadge.setTextColor(Color.parseColor("#F59E0B"))
        }

        binding.tvLexiconDetail.text = buildString {
            if (!snap.modelReady) {
                append("Offline acoustic model is not installed yet.")
            } else {
                append("Model: ")
                append(snap.modelTitle.ifBlank { snap.modelId })
                append(" (")
                append(snap.validatedGrammarPhrasesCount)
                append(" validated wake phrases)\n")
                if (snap.grammarValidationMessage.isNotBlank()) {
                    append(snap.grammarValidationMessage)
                } else if (!snap.bengaliWakeSupported) {
                    append("Note: Bengali script tokens (e.g., \"জারবেস\") are absent from this model's words.txt lexicon — Banglish/South-Asian EN pronunciation is used.")
                }
                if (snap.droppedGrammarTokens.isNotEmpty()) {
                    append("\nOOV tokens filtered: ")
                    append(snap.droppedGrammarTokens.take(6).joinToString(", "))
                }
            }
        }

        // End-to-end latency breakdown
        val stamp = snap.lastLatencyStamp
        binding.tvLatencyBreakdown.text = if (stamp == null) {
            "T0 -> T1 Detect: -- ms\nT1 -> T2 UI Visible: -- ms\nT0 -> T3 Session Ready: -- ms\n(Say \"Jarvis\" to record real wake latency)"
        } else {
            buildString {
                append("Phrase: \"${stamp.phrase}\" (session=${stamp.sessionId})\n")
                append("T0 -> T1 Detect: ${stamp.detectLatencyMs} ms\n")
                append("T1 -> T2 UI Visible: ${if (stamp.t2UiVisibleMs > 0L) "${stamp.uiLatencyMs} ms" else "pending"}\n")
                append("T0 -> T3 Session Ready: ${if (stamp.t3SessionReadyMs > 0L) "${stamp.totalSessionReadyLatencyMs} ms" else "pending"}")
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
