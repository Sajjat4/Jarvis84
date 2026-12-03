package com.jarvis.assistant.ui.home

import android.os.Bundle
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.jarvis.assistant.R
import com.jarvis.assistant.automation.network.NetworkRecoveryManager
import com.jarvis.assistant.automation.state.CentralTaskState
import com.jarvis.assistant.automation.state.CentralTaskStateManager
import com.jarvis.assistant.automation.state.DashboardMetrics
import com.jarvis.assistant.databinding.FragmentUpdatesBinding
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.util.Locale

class UpdatesFragment : Fragment() {

    private var _binding: FragmentUpdatesBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentUpdatesBinding.inflate(inflater, container, false)
        renderFeatureUpdates()
        return binding.root
    }

    private data class FeatureNotice(val feature: String, val title: String, val details: String, val kind: String = "FEATURE")

    private fun renderFeatureUpdates() {
        val features = listOf(
            FeatureNotice("Agent tasks", "Verified actions and recovery", "JARVIS enforces pre-condition, execution, and post-condition verification checks before reporting completion."),
            FeatureNotice("Dynamic Island & Avatar", "Unified background state sync", "Task progress stays visible across apps and shows verified completion animations or clear failure states."),
            FeatureNotice("Network recovery", "Safe offline queueing & backoff", "Transient failures retry with exponential backoff; irreversible actions (calls, messages) require confirmation before resending."),
            FeatureNotice("Voice deduplication", "Single-response guard & echo filter", "Prevents duplicate confirmations and filters JARVIS TTS self-hearing while preserving user barge-in."),
            FeatureNotice("Motion Graphics QA", "Duration & MediaExtractor verification", "Storyboards lock to exact requested duration and exports pass H.264/AAC container sample checks.")
        )
        val list = binding.updatesList
        list.removeAllViews()
        features.forEach { feature ->
            val card = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                background = androidx.core.content.ContextCompat.getDrawable(requireContext(), R.drawable.bg_jarvis_card)
                setPadding(dp(18), dp(18), dp(18), dp(18))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(14)
                }
            }
            card.addView(TextView(requireContext()).apply {
                text = feature.feature.uppercase() + if (feature.kind == "DIAGNOSTIC") "  ·  DIAGNOSTIC" else ""
                textSize = 12f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(themeColor(R.attr.themeAccent))
            })
            card.addView(TextView(requireContext()).apply {
                text = feature.title
                textSize = 15f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(themeColor(R.attr.themeTextPrimary))
                setPadding(0, dp(8), 0, dp(5))
            })
            card.addView(TextView(requireContext()).apply {
                text = feature.details
                textSize = 13f
                setTextColor(themeColor(R.attr.themeTextMuted))
                setLineSpacing(dp(2).toFloat(), 1f)
            })
            list.addView(card)
        }
    }

    private fun bindReliabilityDashboard() {
        binding.btnDashboardCancelPending.setOnClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                NetworkRecoveryManager.cancelAllPendingTasks()
                Toast.makeText(requireContext(), "Pending network tasks cancelled.", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnDashboardRecheckNetwork.setOnClickListener {
            NetworkRecoveryManager.triggerManualResumeCheck()
            Toast.makeText(requireContext(), "Checking connectivity & recovery queue...", Toast.LENGTH_SHORT).show()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    CentralTaskStateManager.dashboardMetrics,
                    CentralTaskStateManager.activeTask,
                    CentralTaskStateManager.recentTasks,
                    NetworkRecoveryManager.networkStatus
                ) { metrics, active, recent, netStatus ->
                    DashboardSnapshot(metrics, active, recent, netStatus.name)
                }.collect { snap ->
                    renderDashboardSnapshot(snap)
                }
            }
        }
    }

    private data class DashboardSnapshot(
        val metrics: DashboardMetrics,
        val activeTask: CentralTaskState?,
        val recentTasks: List<CentralTaskState>,
        val networkStatusName: String
    )

    private fun renderDashboardSnapshot(snap: DashboardSnapshot) {
        val b = _binding ?: return
        val m = snap.metrics
        b.tvDashboardNetworkBadge.text = snap.networkStatusName
        val rateText = if (m.eligibleCompletedCount == 0) {
            "Success Rate: --% (no completed tasks)"
        } else {
            String.format(Locale.US, "Success Rate: %.1f%% (%d/%d verified)", m.successRatePercent, m.verifiedSuccessCount, m.eligibleCompletedCount)
        }
        b.tvDashboardSuccessRate.text = rateText
        val unverifiedTotal = m.verificationTimeoutCount + m.unknownRejectedCount
        b.tvDashboardBreakdown.text =
            "Verified: ${m.verifiedSuccessCount} • Partial: ${m.partialSuccessCount} • Failed: ${m.verifiedFailureCount} • Timeout/Unverified: $unverifiedTotal"
        b.tvDashboardExcluded.text =
            "Excluded from denominator: ${m.cancelledExcludedCount} cancelled, ${m.deduplicatedExcludedCount} deduplicated • Pending offline: ${m.pendingNetworkCount}"

        val active = snap.activeTask
        b.tvDashboardActiveTask.text = if (active != null) {
            "Active [${active.taskId.take(10)}]: ${active.state.label} (${active.progressPercent}%) — ${active.currentStep}"
        } else {
            "Active Task: IDLE"
        }
        b.btnDashboardCancelPending.isEnabled = m.pendingNetworkCount > 0 || (active != null && !active.state.isTerminal)

        val container = b.recentTasksList
        container.removeAllViews()
        val displayTasks = snap.recentTasks.take(6)
        if (displayTasks.isNotEmpty()) {
            container.addView(TextView(requireContext()).apply {
                text = "RECENT VERIFIED TASKS (${displayTasks.size})"
                textSize = 11f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(themeColor(R.attr.themeAccent))
                setPadding(dp(4), 0, 0, dp(8))
            })
        }
        displayTasks.forEach { task ->
            val card = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                background = androidx.core.content.ContextCompat.getDrawable(requireContext(), R.drawable.bg_jarvis_card)
                setPadding(dp(16), dp(14), dp(16), dp(14))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(10)
                }
            }
            card.addView(TextView(requireContext()).apply {
                text = "${task.state.name} • ${task.verificationOutcome.name} • ${task.progressPercent}%"
                textSize = 11f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(themeColor(R.attr.themeAccent))
            })
            card.addView(TextView(requireContext()).apply {
                text = task.command.ifBlank { task.intent }
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(themeColor(R.attr.themeTextPrimary))
                setPadding(0, dp(4), 0, dp(4))
            })
            val evidenceLine = if (task.evidenceLogs.isNotEmpty()) {
                task.evidenceLogs.joinToString("\n") { ev ->
                    "${if (ev.passed) "[PASS]" else "[FAIL]"} ${ev.checkName}: ${ev.detail}"
                }
            } else {
                task.evidenceSummary.ifBlank { task.currentStep }
            }
            card.addView(TextView(requireContext()).apply {
                text = evidenceLine
                textSize = 12f
                setTextColor(themeColor(R.attr.themeTextMuted))
            })
            container.addView(card)
        }
    }

    private fun themeColor(attribute: Int): Int {
        val value = TypedValue()
        requireContext().theme.resolveAttribute(attribute, value, true)
        return value.data
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        com.jarvis.assistant.util.ThemeManager.applyDynamicBackground(binding.root)
        bindReliabilityDashboard()
    }

    override fun onResume() {
        super.onResume()
        if (_binding != null) {
            com.jarvis.assistant.util.ThemeManager.applyDynamicBackground(binding.root)
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && _binding != null) {
            binding.root.visibility = View.VISIBLE
            com.jarvis.assistant.util.ThemeManager.applyDynamicBackground(binding.root)
        } else if (hidden && _binding != null) {
            binding.root.visibility = View.GONE
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
