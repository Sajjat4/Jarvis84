package com.jarvis.assistant.ui.settings

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.audio.OfflineModelDownloadState
import com.jarvis.assistant.audio.OfflineVoiceModelManager
import com.jarvis.assistant.audio.OfflineVoiceModelSpec
import com.jarvis.assistant.audio.WakeSensitivity
import com.jarvis.assistant.audio.WakeWordMatcher
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.data.model.GeminiConstants
import com.jarvis.assistant.databinding.FragmentSettingsBinding
import com.jarvis.assistant.ui.memory.MemoryActivity
import com.jarvis.assistant.ui.permission.PermissionActivity
import com.jarvis.assistant.ui.voice.VoiceEnrollmentActivity
import com.jarvis.assistant.automation.network.NetworkRecoveryManager
import com.jarvis.assistant.automation.state.CentralTaskStateManager
import com.jarvis.assistant.util.PermissionHelper
import com.jarvis.assistant.wake.JarvisAssistantRoleManager
import com.jarvis.assistant.wake.WakeWordRuntimeController
import com.jarvis.assistant.wake.WakeWordRuntimeState
import kotlinx.coroutines.launch

class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!
    private val preferences by lazy { JarvisApp.instance.preferences }

    private val assistantRoleLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) {
        if (isAdded && _binding != null) {
            updateAssistantAndBatteryCards()
            viewLifecycleOwner.lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                WakeWordRuntimeController.refreshStatus(requireContext().applicationContext)
            }
        }
    }

    private val importModelZipLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        val ctx = context ?: return@registerForActivityResult
        if (uri == null) return@registerForActivityResult
        Toast.makeText(ctx, "Importing & verifying offline model...", Toast.LENGTH_SHORT).show()
        OfflineVoiceModelManager.importLocalZipUri(ctx, uri, JarvisApp.instance.appScope) { success, message ->
            if (success) {
                val appCtx = ctx.applicationContext
                preferences.continueListeningWhenUiClosed = true
                preferences.wakeWordDesiredActive = true
                JarvisApp.instance.appScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    WakeWordRuntimeController.refreshStatus(appCtx)
                    WakeWordRuntimeController.ensureBackgroundWakeWordRunning(appCtx, "local_model_imported")
                }
                JarvisConversationService.restartWakeWordIfStandby()
                if (isAdded) {
                    loadUserData(forceHeavyChecks = false)
                    Toast.makeText(ctx, "Offline model ready! Say 'Hey Jarvis' anytime.", Toast.LENGTH_LONG).show()
                }
            } else if (isAdded) {
                Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun launchDirectLocalModelPicker() {
        importModelZipLauncher.launch(
            arrayOf(
                "application/zip",
                "application/x-zip-compressed",
                "application/octet-stream",
                "*/*"
            )
        )
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    private var lastSettingsRefreshAtMs: Long = 0L
    private var lastBgThemeKey: String = ""
    private var lastBgCustomHex: String = ""
    @Volatile
    private var isSettingsScrolling: Boolean = false
    private var hasPendingDeferredUiRefresh: Boolean = false
    private var pendingDeferredFullRefresh: Boolean = false
    private var latestWakeSnapshot: com.jarvis.assistant.wake.WakeWordRuntimeSnapshot? = null
    private var latestDiagSummary: com.jarvis.assistant.diagnostics.DiagnosticSummary? = null
    private var latestWakeCallSummary: com.jarvis.assistant.wake.WakeCallCaptureSummary? = null
    private var pendingFlowDashRefresh: Boolean = false
    private val mainScrollHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val scrollSettleRunnable = Runnable {
        isSettingsScrolling = false
        if (hasPendingDeferredUiRefresh && isAdded && _binding != null && !isHidden) {
            hasPendingDeferredUiRefresh = false
            val needsFull = pendingDeferredFullRefresh
            pendingDeferredFullRefresh = false
            applyDeferredFlowSnapshots()
            if (needsFull) {
                loadUserData(forceHeavyChecks = false)
            }
        }
    }

    private fun applyBackgroundIfChanged() {
        val b = _binding ?: return
        val key = preferences.appTheme
        val custom = preferences.customThemeColor
        if (lastBgThemeKey != key || lastBgCustomHex != custom) {
            lastBgThemeKey = key
            lastBgCustomHex = custom
            com.jarvis.assistant.util.ThemeManager.applyDynamicBackground(b.root)
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        applyBackgroundIfChanged()

        com.jarvis.assistant.ui.widget.ButterflyButtonEffect.attach(
            binding.btnUnifiedSetupHub,
            style = com.jarvis.assistant.ui.widget.ButterflyButtonEffect.Style.HERO_CTA,
            cornerRadiusDp = 24f
        )

        binding.scrollViewSettings.isFocusable = false
        binding.scrollViewSettings.isFocusableInTouchMode = false

        var lastScrollRescheduleMs = 0L
        binding.scrollViewSettings.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN,
                android.view.MotionEvent.ACTION_MOVE -> {
                    isSettingsScrolling = true
                    com.jarvis.assistant.ui.widget.ButterflyButtonEffect.notifyScrollActivity()
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastScrollRescheduleMs >= 60L) {
                        lastScrollRescheduleMs = now
                        mainScrollHandler.removeCallbacks(scrollSettleRunnable)
                        mainScrollHandler.postDelayed(scrollSettleRunnable, 550L)
                    }
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    com.jarvis.assistant.ui.widget.ButterflyButtonEffect.notifyScrollActivity()
                    mainScrollHandler.removeCallbacks(scrollSettleRunnable)
                    mainScrollHandler.postDelayed(scrollSettleRunnable, 450L)
                }
            }
            false
        }

        binding.scrollViewSettings.setOnScrollChangeListener { _, _, _, _, _ ->
            isSettingsScrolling = true
            com.jarvis.assistant.ui.widget.ButterflyButtonEffect.notifyScrollActivity()
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastScrollRescheduleMs >= 60L) {
                lastScrollRescheduleMs = now
                mainScrollHandler.removeCallbacks(scrollSettleRunnable)
                mainScrollHandler.postDelayed(scrollSettleRunnable, 450L)
            }
        }

        loadUserData(forceHeavyChecks = true)
        setupClickListeners()
        observeOfflineModelState()
    }

    private fun TextView.setTextIfChanged(nextText: CharSequence) {
        if (text?.toString() != nextText.toString()) {
            text = nextText
        }
    }

    private fun android.widget.CompoundButton.setCheckedIfChanged(desired: Boolean) {
        if (isChecked != desired) {
            isChecked = desired
        }
    }

    private fun TextView.setBadgeIfChanged(nextText: CharSequence, textColor: Int, bgResId: Int) {
        setTextIfChanged(nextText)
        if (currentTextColor != textColor) {
            setTextColor(textColor)
        }
        val tagKey = 0x4A564247 // "JVBG"
        if (getTag(tagKey) != bgResId) {
            setTag(tagKey, bgResId)
            setBackgroundResource(bgResId)
        }
    }

    override fun onResume() {
        super.onResume()
        if (_binding != null && !isHidden) {
            applyBackgroundIfChanged()
            loadUserData(forceHeavyChecks = false)
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && _binding != null) {
            binding.root.visibility = View.VISIBLE
            com.jarvis.assistant.ui.widget.ButterflyButtonEffect.setSessionIdlePaused(
                JarvisConversationService.isSessionOn.value
            )
            applyBackgroundIfChanged()
            loadUserData(forceHeavyChecks = false)
        } else if (hidden && _binding != null) {
            com.jarvis.assistant.ui.widget.ButterflyButtonEffect.setSessionIdlePaused(
                JarvisConversationService.isSessionOn.value
            )
            binding.root.visibility = View.GONE
        }
    }

    private fun loadUserData(forceHeavyChecks: Boolean = false) {
        if (!forceHeavyChecks && isSettingsScrolling) {
            hasPendingDeferredUiRefresh = true
            pendingDeferredFullRefresh = true
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (!forceHeavyChecks && now - lastSettingsRefreshAtMs < 350L) {
            return
        }
        lastSettingsRefreshAtMs = now

        val userName = preferences.userName.ifBlank { "Sajjat Hossain" }
        binding.tvProfileName.setTextIfChanged(userName)
        binding.tvProfileSubtitle.setTextIfChanged("JARVIS OPERATOR • PRIMARY USER")

        // Owner Voice Profile Status (5-sample wake enrollment)
        val hasVoiceProfile = preferences.hasOwnerVoiceProfile()
        if (hasVoiceProfile) {
            val sampleCount = preferences.ownerVoiceSampleCount.coerceAtLeast(1)
            binding.tvOwnerVoiceBadge.setBadgeIfChanged(
                "ACTIVE",
                Color.parseColor("#10B981"),
                R.drawable.bg_jarvis_status_badge_green
            )
            binding.tvOwnerVoiceSubtitle.setTextIfChanged("Voice Profile Active ($sampleCount samples) • Tap to manage or retrain")

            binding.tvProfileVoiceStatus.setTextIfChanged("VOICE ENROLLED")
            binding.tvProfileVoiceStatus.setTextColor(Color.parseColor("#10B981"))
            val badgeKey = 0x4A564247
            if (binding.chipProfileVoiceStatus.getTag(badgeKey) != R.drawable.bg_jarvis_status_badge_green) {
                binding.chipProfileVoiceStatus.setTag(badgeKey, R.drawable.bg_jarvis_status_badge_green)
                binding.chipProfileVoiceStatus.setBackgroundResource(R.drawable.bg_jarvis_status_badge_green)
                binding.ivProfileVoiceBadgeIcon.setImageResource(R.drawable.ic_verified_badge)
                binding.ivProfileVoiceBadgeIcon.imageTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#10B981"))
            }
        } else {
            val sapphire = ContextCompat.getColor(requireContext(), R.color.accent_sapphire)
            binding.tvOwnerVoiceBadge.setBadgeIfChanged(
                "SETUP",
                sapphire,
                R.drawable.bg_jarvis_status_badge
            )
            binding.tvOwnerVoiceSubtitle.setTextIfChanged("Not enrolled • Tap to record 5 wake-phrase samples")

            binding.tvProfileVoiceStatus.setTextIfChanged("ENROLL VOICE")
            binding.tvProfileVoiceStatus.setTextColor(sapphire)
            val badgeKey = 0x4A564247
            if (binding.chipProfileVoiceStatus.getTag(badgeKey) != R.drawable.bg_jarvis_status_badge) {
                binding.chipProfileVoiceStatus.setTag(badgeKey, R.drawable.bg_jarvis_status_badge)
                binding.chipProfileVoiceStatus.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
                binding.ivProfileVoiceBadgeIcon.setImageResource(R.drawable.ic_settings_owner_voice)
                binding.ivProfileVoiceBadgeIcon.imageTintList = android.content.res.ColorStateList.valueOf(sapphire)
            }
        }

        // Language
        binding.tvCurrentLanguage.setTextIfChanged(preferences.language)

        // Persona & Voice
        val currentPersona = preferences.personality
        val currentVoice = preferences.voice
        binding.tvCurrentPersona.setTextIfChanged("$currentPersona • Voice: $currentVoice")
        binding.tvProfilePersonaChip.setTextIfChanged(currentPersona.uppercase())

        // Silent Execution Mode & Step Status (avoid firing change listeners redundantly)
        binding.switchSilentMode.setCheckedIfChanged(preferences.isSilentExecutionMode)
        binding.switchStepByStepStatus.setCheckedIfChanged(preferences.isStepByStepStatusEnabled)

        // Model — exact resolved model ID
        val modelDisplay = GeminiConstants.resolveExactModel(preferences.aiModel).removePrefix("models/")
        binding.tvCurrentModel.setTextIfChanged("$modelDisplay • Live WebSocket")

        // Theme
        binding.tvCurrentTheme.setTextIfChanged(
            when (preferences.appTheme) {
                "dark" -> "Obsidian Black"
                "red" -> "Red Theme"
                "sunset" -> "Sunset Theme"
                "custom" -> "Custom (${preferences.customThemeColor})"
                else -> "Light Theme"
            }
        )

        // Edge Lighting toggle (actual PermissionHelper Binder IPC check happens off-main below)
        binding.switchEdgeLighting.setCheckedIfChanged(preferences.isEdgeLightingEnabled)

        // VAD Interruption (Barge-In)
        binding.switchVadBargeIn.setCheckedIfChanged(preferences.vadBargeInEnabled)
        updateVadSubtitle()

        // Network & Automation Recovery
        binding.switchAutoRetry.setCheckedIfChanged(preferences.isAutoRetryEnabled)
        binding.switchResumePending.setCheckedIfChanged(preferences.isResumePendingTasksEnabled)
        binding.tvRetryLimitValue.setTextIfChanged("Max ${preferences.retryLimit} automatic retries")
        binding.tvRetryDelayValue.setTextIfChanged("Base delay: ${preferences.retryDelaySec} seconds")
        binding.switchWifiOnlyDownloads.setCheckedIfChanged(preferences.isWifiOnlyDownloadsEnabled)
        binding.switchMobileDataAllowed.setCheckedIfChanged(preferences.isMobileDataAllowed)
        updatePendingQueueSummary()

        binding.switchContinueListeningBg.setOnCheckedChangeListener(null)
        binding.switchContinueListeningBg.setCheckedIfChanged(preferences.continueListeningWhenUiClosed)
        binding.switchContinueListeningBg.setOnCheckedChangeListener { _, isChecked ->
            preferences.continueListeningWhenUiClosed = isChecked
            preferences.wakeWordDesiredActive = isChecked
            val appCtx = requireContext().applicationContext
            viewLifecycleOwner.lifecycleScope.launch {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    if (isChecked) {
                        WakeWordRuntimeController.ensureBackgroundWakeWordRunning(appCtx, "settings_toggle_on")
                    } else {
                        WakeWordRuntimeController.stopBackgroundWakeWord(appCtx, disablePreference = true)
                    }
                }
                if (isAdded) {
                    Toast.makeText(
                        requireContext(),
                        if (isChecked) "Wake Up Detection enabled" else "Wake Up Detection disabled",
                        Toast.LENGTH_SHORT
                    ).show()
                    updateAssistantAndBatteryCards()
                }
            }
        }

        updateWakeSensitivityRow()

        binding.switchScreenOffMonitoring.setOnCheckedChangeListener(null)
        binding.switchScreenOffMonitoring.setCheckedIfChanged(preferences.screenOffMonitoringEnabled)
        binding.switchScreenOffMonitoring.setOnCheckedChangeListener { _, isChecked ->
            preferences.screenOffMonitoringEnabled = isChecked
            val appCtx = requireContext().applicationContext
            viewLifecycleOwner.lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                WakeWordRuntimeController.refreshStatus(appCtx)
            }
            Toast.makeText(
                requireContext(),
                if (isChecked) "Screen-off wake monitoring enabled" else "Screen-off wake monitoring disabled",
                Toast.LENGTH_SHORT
            ).show()
        }

        // Consolidate ALL slow disk walks, Binder permission IPCs, Social Vault IO, & Role/PowerManager checks off-main
        val appCtx = requireContext().applicationContext
        val doneChecklistIds = preferences.getOemChecklistDoneSet()
        viewLifecycleOwner.lifecycleScope.launch {
            val snapshot = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.jarvis.assistant.wake.WakeCallRecordingStore.initialize(appCtx)
                OfflineVoiceModelManager.refreshStatus(appCtx, force = forceHeavyChecks)
                if (forceHeavyChecks) {
                    WakeWordRuntimeController.refreshStatus(appCtx)
                }
                com.jarvis.assistant.data.social.SocialMediaDataRepository.initialize(appCtx)
                val vault = com.jarvis.assistant.data.social.SocialMediaDataRepository.getCurrent(appCtx)
                val role = JarvisAssistantRoleManager.inspectStatus(appCtx)
                val battery = PermissionHelper.hasBatteryOptimizationPermission(appCtx)
                val report = com.jarvis.assistant.wake.OemReliabilityInspector.inspect(appCtx, doneChecklistIds)
                val hasMic = PermissionHelper.hasRecordAudioPermission(appCtx)
                val hasNotif = PermissionHelper.hasNotificationPermission(appCtx)
                val hasLoc = PermissionHelper.hasLocationPermission(appCtx)
                val hasA11y = PermissionHelper.isAccessibilityServiceEnabled(appCtx)
                val hasOverlay = PermissionHelper.hasOverlayPermission(appCtx)
                val offlineBrain = com.jarvis.assistant.offline.OfflineBrainRouter.refreshStatus(appCtx)
                QuintupleHolder(
                    role = role,
                    battery = battery,
                    vault = vault,
                    reliability = report,
                    hasMic = hasMic,
                    hasNotif = hasNotif,
                    hasLoc = hasLoc,
                    hasA11y = hasA11y,
                    hasOverlay = hasOverlay,
                    offlineBrain = offlineBrain
                )
            }
            if (isAdded && _binding != null && !isHidden) {
                if (isSettingsScrolling) {
                    hasPendingDeferredUiRefresh = true
                    pendingDeferredFullRefresh = true
                    return@launch
                }
                val savedScrollY = binding.scrollViewSettings.scrollY
                applyUnifiedApiAndPermissionsStatusSnapshot(snapshot)
                applyEdgeLightingOverlayText(snapshot.hasOverlay)
                applyOfflineAiHubCardSnapshot(snapshot.offlineBrain)
                applyAssistantAndBatteryCards(snapshot.role, snapshot.battery)
                applySocialVaultCard(snapshot.vault)
                applyReliabilityScoreBadge(snapshot.reliability)
                if (savedScrollY > 0 && binding.scrollViewSettings.scrollY != savedScrollY) {
                    binding.scrollViewSettings.scrollTo(0, savedScrollY)
                }
            }
        }
    }

    private data class QuintupleHolder(
        val role: com.jarvis.assistant.wake.AssistantRoleStatus,
        val battery: Boolean,
        val vault: com.jarvis.assistant.data.social.FacebookVaultData,
        val reliability: com.jarvis.assistant.wake.ReliabilityReport,
        val hasMic: Boolean,
        val hasNotif: Boolean,
        val hasLoc: Boolean,
        val hasA11y: Boolean,
        val hasOverlay: Boolean,
        val offlineBrain: com.jarvis.assistant.offline.ActiveBrainStatus
    )

    private fun applyReliabilityScoreBadge(report: com.jarvis.assistant.wake.ReliabilityReport) {
        val b = _binding ?: return
        b.tvReliabilityChecklistSubtitle.setTextIfChanged(
            "${report.oemFamily.displayName} • ${report.summaryHeadline}"
        )
        when {
            report.healthScore >= 85 -> b.tvReliabilityScoreBadge.setBadgeIfChanged(
                "${report.healthScore}/100",
                Color.parseColor("#10B981"),
                R.drawable.bg_jarvis_status_badge_green
            )
            report.healthScore >= 65 -> b.tvReliabilityScoreBadge.setBadgeIfChanged(
                "${report.healthScore}/100",
                Color.parseColor("#F59E0B"),
                R.drawable.bg_jarvis_status_badge
            )
            else -> b.tvReliabilityScoreBadge.setBadgeIfChanged(
                "${report.healthScore}/100",
                Color.parseColor("#EF4444"),
                R.drawable.bg_jarvis_status_badge
            )
        }
    }

    private fun applySocialVaultCard(fbVault: com.jarvis.assistant.data.social.FacebookVaultData) {
        val b = _binding ?: return
        val ctx = context ?: return
        val friendCount = fbVault.friends.size
        val ownerSet = fbVault.accountOwnerName.isNotBlank() || fbVault.accountEmailOrPhone.isNotBlank()
        if (friendCount > 0 || ownerSet) {
            val ownerLabel = fbVault.accountOwnerName.ifBlank { fbVault.accountEmailOrPhone }.ifBlank { "Account linked" }
            b.tvSocialMediaSubtitle.setTextIfChanged("$ownerLabel • $friendCount verified friend(s)")
            b.tvSocialMediaBadge.setBadgeIfChanged(
                if (friendCount > 0) "$friendCount SAVED" else "SAVED",
                Color.parseColor("#10B981"),
                R.drawable.bg_jarvis_status_badge_green
            )
        } else {
            b.tvSocialMediaSubtitle.setTextIfChanged("Save verified Facebook friends & account data")
            b.tvSocialMediaBadge.setBadgeIfChanged(
                "SETUP",
                ContextCompat.getColor(ctx, R.color.accent_sapphire),
                R.drawable.bg_jarvis_status_badge
            )
        }
    }

    private fun updateWakeSensitivityRow() {
        val b = _binding ?: return
        val sens = WakeSensitivity.fromPref(preferences.wakeUpSensitivity)
        b.tvWakeUpSensitivitySubtitle.setTextIfChanged("${sens.prefValue} • ${sens.description}")
        when (sens) {
            WakeSensitivity.HIGH -> b.tvWakeUpSensitivityBadge.setBadgeIfChanged(
                sens.badgeLabel,
                Color.parseColor("#10B981"),
                R.drawable.bg_jarvis_status_badge_green
            )
            WakeSensitivity.LOW -> b.tvWakeUpSensitivityBadge.setBadgeIfChanged(
                sens.badgeLabel,
                Color.parseColor("#F59E0B"),
                R.drawable.bg_jarvis_status_badge
            )
            WakeSensitivity.NORMAL -> b.tvWakeUpSensitivityBadge.setBadgeIfChanged(
                sens.badgeLabel,
                ContextCompat.getColor(requireContext(), R.color.accent_sapphire),
                R.drawable.bg_jarvis_status_badge
            )
        }
    }

    private fun applyEdgeLightingOverlayText(hasOverlay: Boolean) {
        val b = _binding ?: return
        b.tvEdgeLightingStatus.setTextIfChanged(
            if (!hasOverlay) {
                "Permission required • Tap to enable Display over other apps"
            } else if (preferences.isEdgeLightingEnabled) {
                "Active outside app • Theme-reactive RGB flow"
            } else {
                "Disabled • Tap to activate"
            }
        )
    }

    private fun applyUnifiedApiAndPermissionsStatusSnapshot(snapshot: QuintupleHolder) {
        val b = _binding ?: return

        val keyPool = com.jarvis.assistant.data.preferences.GeminiApiKeyManager.getPool(preferences)
        val activeKey = keyPool.getActiveKey().trim().ifBlank { preferences.apiKey.trim() }
        val liveErrCode = JarvisConversationService.liveError.value?.errorCode
        val isInvalidKey = liveErrCode == "API_KEY_INVALID"
        val hasApiKey = activeKey.isNotBlank() && !isInvalidKey

        when {
            isInvalidKey -> b.tvApiKeyBadge.setBadgeIfChanged("INVALID", Color.parseColor("#EF4444"), R.drawable.bg_jarvis_status_badge)
            hasApiKey -> {
                val count = keyPool.getKeys().size.coerceAtLeast(1)
                b.tvApiKeyBadge.setBadgeIfChanged(
                    if (count > 1) "$count KEYS" else "READY",
                    Color.parseColor("#10B981"),
                    R.drawable.bg_jarvis_status_badge_green
                )
            }
            else -> b.tvApiKeyBadge.setBadgeIfChanged("MISSING", Color.parseColor("#F59E0B"), R.drawable.bg_jarvis_status_badge)
        }

        val coreChecks = listOf(snapshot.hasMic, snapshot.hasNotif, snapshot.hasLoc, snapshot.hasA11y, snapshot.hasOverlay)
        val grantedCount = coreChecks.count { it }

        if (grantedCount == coreChecks.size) {
            b.tvPermissionsBadge.setBadgeIfChanged(
                "$grantedCount/${coreChecks.size} ACTIVE",
                Color.parseColor("#10B981"),
                R.drawable.bg_jarvis_status_badge_green
            )
        } else {
            b.tvPermissionsBadge.setBadgeIfChanged(
                "$grantedCount/${coreChecks.size} ACTIVE",
                Color.parseColor("#F59E0B"),
                R.drawable.bg_jarvis_status_badge
            )
        }

        val missingLabels = buildList {
            if (!hasApiKey) add(if (isInvalidKey) "Valid API key" else "API key")
            if (!snapshot.hasMic) add("Mic")
            if (!snapshot.hasNotif) add("Notifications")
            if (!snapshot.hasLoc) add("Location")
            if (!snapshot.hasA11y) add("Accessibility")
        }

        if (missingLabels.isEmpty()) {
            b.tvSetupReadinessTitle.setTextIfChanged("All API Keys & Permissions Ready")
            b.tvSetupReadinessSubtitle.setTextIfChanged("Voice assistant, weather location, and automation are active")
            b.tvSetupReadinessBadge.setBadgeIfChanged("READY", Color.parseColor("#10B981"), R.drawable.bg_jarvis_status_badge_green)
            b.btnUnifiedSetupHub.setTextIfChanged("Manage API Keys & Permissions")
        } else {
            b.tvSetupReadinessTitle.setTextIfChanged(if (!hasApiKey) "Gemini API Key Needed" else "Setup Action Recommended")
            b.tvSetupReadinessSubtitle.setTextIfChanged("Missing: ${missingLabels.joinToString(", ")}")
            b.tvSetupReadinessBadge.setBadgeIfChanged(
                if (!hasApiKey) "API KEY" else "${missingLabels.size} NEEDED",
                if (isInvalidKey) Color.parseColor("#EF4444") else Color.parseColor("#F59E0B"),
                R.drawable.bg_jarvis_status_badge
            )
            b.btnUnifiedSetupHub.setTextIfChanged(if (!hasApiKey) "Configure API Key & Permissions" else "Complete Missing Permissions")
        }
    }

    private fun applyOfflineAiHubCardSnapshot(brain: com.jarvis.assistant.offline.ActiveBrainStatus) {
        val b = _binding ?: return
        val uiCtx = context ?: return
        b.tvOfflineAiHubSubtitle.setTextIfChanged(brain.statusDetailBn)
        when {
            brain.effectiveOfflineActive && brain.hasInstalledLlm -> {
                b.tvOfflineAiHubBadge.setBadgeIfChanged(
                    "সক্রিয়",
                    Color.parseColor("#06B6D4"),
                    R.drawable.bg_jarvis_status_badge_green
                )
            }
            brain.hasInstalledLlm -> {
                b.tvOfflineAiHubBadge.setBadgeIfChanged(
                    "প্রস্তুত",
                    Color.parseColor("#10B981"),
                    R.drawable.bg_jarvis_status_badge_green
                )
            }
            else -> {
                b.tvOfflineAiHubBadge.setBadgeIfChanged(
                    "মডেল নেই",
                    ContextCompat.getColor(uiCtx, R.color.accent_sapphire),
                    R.drawable.bg_jarvis_status_badge
                )
            }
        }
    }

    private fun updateAssistantAndBatteryCards() {
        val ctx = context?.applicationContext ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val (roleStatus, batteryUnrestricted) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                JarvisAssistantRoleManager.inspectStatus(ctx) to PermissionHelper.hasBatteryOptimizationPermission(ctx)
            }
            if (isAdded && _binding != null) {
                applyAssistantAndBatteryCards(roleStatus, batteryUnrestricted)
            }
        }
    }

    private fun applyAssistantAndBatteryCards(
        roleStatus: com.jarvis.assistant.wake.AssistantRoleStatus,
        batteryUnrestricted: Boolean
    ) {
        val b = _binding ?: return
        val ctx = context ?: return
        b.tvDefaultAssistantSubtitle.setTextIfChanged(
            if (roleStatus.isDefaultAssistant) {
                "${roleStatus.summaryLabel} • Tap to manage in Android Settings"
            } else {
                "${roleStatus.summaryLabel} • Tap to open Digital Assistant settings"
            }
        )
        if (roleStatus.isDefaultAssistant) {
            b.tvDefaultAssistantBadge.setBadgeIfChanged("ACTIVE", Color.parseColor("#10B981"), R.drawable.bg_jarvis_status_badge_green)
        } else {
            b.tvDefaultAssistantBadge.setBadgeIfChanged(
                "SET DEFAULT",
                ContextCompat.getColor(ctx, R.color.accent_sapphire),
                R.drawable.bg_jarvis_status_badge
            )
        }

        b.tvBatteryUsageSubtitle.setTextIfChanged(
            if (batteryUnrestricted) {
                "Unrestricted battery active • Protected against background sleep"
            } else {
                "Optimized by OS • Tap to allow Unrestricted Battery"
            }
        )
        if (batteryUnrestricted) {
            b.tvBatteryUsageBadge.setBadgeIfChanged("OPTIMAL", Color.parseColor("#10B981"), R.drawable.bg_jarvis_status_badge_green)
        } else {
            b.tvBatteryUsageBadge.setBadgeIfChanged("ALLOW", Color.parseColor("#F59E0B"), R.drawable.bg_jarvis_status_badge)
        }
    }

    private fun updatePendingQueueSummary() {
        val b = _binding ?: return
        val pendingCount = CentralTaskStateManager.dashboardMetrics.value.pendingNetworkCount
        val status = NetworkRecoveryManager.networkStatus.value.name
        b.tvPendingTasksSummary.setTextIfChanged("$pendingCount pending tasks queued • Network: $status")
        val canCancel = pendingCount > 0
        if (b.btnCancelPendingTasks.isEnabled != canCancel) {
            b.btnCancelPendingTasks.isEnabled = canCancel
        }
    }

    private fun updateVadSubtitle() {
        val b = _binding ?: return
        b.tvVadSensitivitySubtitle.setTextIfChanged(
            if (preferences.vadBargeInEnabled) {
                "Sensitivity: ${preferences.vadSensitivity} • Tap to tune barge-in"
            } else {
                "Barge-In Paused • Tap to adjust sensitivity"
            }
        )
    }

    private fun applyDeferredFlowSnapshots() {
        val b = _binding ?: return
        if (isHidden || isSettingsScrolling) return
        val savedScrollY = b.scrollViewSettings.scrollY
        if (pendingFlowDashRefresh) {
            pendingFlowDashRefresh = false
            updatePendingQueueSummary()
        }
        latestWakeSnapshot?.let { applyWakeSnapshot(it) }
        latestDiagSummary?.let { applyDiagnosticsSummary(it) }
        latestWakeCallSummary?.let { applyWakeCallSummary(it) }
        if (savedScrollY > 0 && b.scrollViewSettings.scrollY != savedScrollY) {
            b.scrollViewSettings.scrollTo(0, savedScrollY)
        }
    }

    private fun applyWakeSnapshot(snap: com.jarvis.assistant.wake.WakeWordRuntimeSnapshot) {
        val b = _binding ?: return
        val ctx = context ?: return
        b.tvContinueListeningSubtitle.setTextIfChanged(
            when {
                !snap.isBackgroundMonitoringEnabled -> "Disabled • Tap for wake phrases & details"
                snap.isMicCapturingForWakeWord -> "Listening (${snap.sensitivityLabel}) • Say \"Hey Jarvis\""
                else -> "${snap.state.label} • ${snap.statusDetail}"
            }
        )
        when (snap.state) {
            WakeWordRuntimeState.LISTENING -> {
                b.tvWakeUpDetectionBadge.setBadgeIfChanged(
                    "ACTIVE",
                    Color.parseColor("#10B981"),
                    R.drawable.bg_jarvis_status_badge_green
                )
            }
            WakeWordRuntimeState.MODEL_NOT_DOWNLOADED,
            WakeWordRuntimeState.PAUSED,
            WakeWordRuntimeState.PAUSED_CALL,
            WakeWordRuntimeState.PAUSED_FOCUS_LOSS,
            WakeWordRuntimeState.PAUSED_HANDOFF -> {
                b.tvWakeUpDetectionBadge.setBadgeIfChanged(
                    if (snap.state == WakeWordRuntimeState.MODEL_NOT_DOWNLOADED) "NEEDS MODEL" else "PAUSED",
                    Color.parseColor("#F59E0B"),
                    R.drawable.bg_jarvis_status_badge
                )
            }
            WakeWordRuntimeState.BLOCKED_BG_MIC,
            WakeWordRuntimeState.BLOCKED_BG_START,
            WakeWordRuntimeState.BLOCKED_PERMISSION,
            WakeWordRuntimeState.BLOCKED_MIC_OFF,
            WakeWordRuntimeState.ERROR,
            WakeWordRuntimeState.AUDIO_BUSY -> {
                b.tvWakeUpDetectionBadge.setBadgeIfChanged(
                    if (snap.state.isBlockedState()) "ACTION NEEDED" else snap.state.label.uppercase(),
                    Color.parseColor("#EF4444"),
                    R.drawable.bg_jarvis_status_badge
                )
            }
            WakeWordRuntimeState.DISABLED,
            WakeWordRuntimeState.STOPPED_BY_USER -> {
                b.tvWakeUpDetectionBadge.setBadgeIfChanged(
                    "OFF",
                    ContextCompat.getColor(ctx, R.color.text_muted),
                    R.drawable.bg_jarvis_status_badge
                )
            }
            else -> {
                b.tvWakeUpDetectionBadge.setBadgeIfChanged(
                    snap.state.label.uppercase(),
                    ContextCompat.getColor(ctx, R.color.accent_sapphire),
                    R.drawable.bg_jarvis_status_badge
                )
            }
        }
        b.tvWakeDiagnosticsSubtitle.setTextIfChanged(
            "Service: ${if (snap.isForegroundServiceActive) "Running" else "Idle"} • Mic: ${if (snap.isMicCapturingForWakeWord) "Active" else snap.state.label} • ${snap.sensitivityLabel}"
        )
    }

    private fun applyDiagnosticsSummary(summary: com.jarvis.assistant.diagnostics.DiagnosticSummary) {
        val b = _binding ?: return
        b.tvDiagnosticsSubtitle.setTextIfChanged(
            if (summary.isEnabled) {
                "${summary.totalCount} events logged • ${summary.issueCount} retries/issues • Filter & Export"
            } else {
                "Paused (${summary.totalCount} saved events) • Tap to view or export"
            }
        )
        if (summary.isEnabled) {
            b.tvDiagnosticsBadge.setBadgeIfChanged(
                if (summary.totalCount > 0) "${summary.totalCount} REC" else "REC ON",
                Color.parseColor("#10B981"),
                R.drawable.bg_jarvis_status_badge_green
            )
        } else {
            b.tvDiagnosticsBadge.setBadgeIfChanged(
                "PAUSED",
                Color.parseColor("#F59E0B"),
                R.drawable.bg_jarvis_status_badge
            )
        }
    }

    private fun applyWakeCallSummary(summary: com.jarvis.assistant.wake.WakeCallCaptureSummary) {
        val b = _binding ?: return
        val ctx = context ?: return
        val saveEnabled = preferences.saveWakeWordCallAudioEnabled
        b.tvWakeCallRecordingsSubtitle.setTextIfChanged(
            if (!saveEnabled) {
                "Auto-capture paused • Tap to enable or play saved clips"
            } else if (summary.totalCount > 0) {
                "${summary.totalCount} saved (${summary.rejectedOrMissedCount} missed, ${summary.acceptedCount} woke) • Tap to play"
            } else {
                "Saves closed-app standby calls for offline debugging"
            }
        )
        if (!saveEnabled) {
            b.tvWakeCallRecordingsBadge.setBadgeIfChanged(
                "OFF",
                ContextCompat.getColor(ctx, R.color.text_muted),
                R.drawable.bg_jarvis_status_badge
            )
        } else if (summary.totalCount > 0) {
            b.tvWakeCallRecordingsBadge.setBadgeIfChanged(
                "${summary.totalCount} CLIPS",
                Color.parseColor("#10B981"),
                R.drawable.bg_jarvis_status_badge_green
            )
        } else {
            b.tvWakeCallRecordingsBadge.setBadgeIfChanged(
                "READY",
                ContextCompat.getColor(ctx, R.color.accent_sapphire),
                R.drawable.bg_jarvis_status_badge
            )
        }
    }

    private fun observeOfflineModelState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                JarvisConversationService.isSessionOn.collect { isSessionActive ->
                    com.jarvis.assistant.ui.widget.ButterflyButtonEffect.setSessionIdlePaused(isSessionActive)
                }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                OfflineVoiceModelManager.state.collect { state ->
                    val b = _binding ?: return@collect
                    if (isHidden || (isSettingsScrolling && state is OfflineModelDownloadState.Downloading)) {
                        hasPendingDeferredUiRefresh = true
                        return@collect
                    }
                    when (state) {
                        is OfflineModelDownloadState.NotDownloaded -> {
                            b.tvOfflineModelSubtitle.setTextIfChanged("System offline standby active • Download (~36 MB) for Banglish/EN")
                            b.tvOfflineModelBadge.setBadgeIfChanged(
                                "DOWNLOAD",
                                ContextCompat.getColor(requireContext(), R.color.accent_sapphire),
                                R.drawable.bg_jarvis_status_badge
                            )
                        }
                        is OfflineModelDownloadState.Downloading -> {
                            val progressLabel = if (state.totalMb > 0f) {
                                String.format("%.1f / %.1f MB", state.downloadedMb, state.totalMb)
                            } else {
                                String.format("%.1f MB", state.downloadedMb)
                            }
                            b.tvOfflineModelSubtitle.setTextIfChanged("Downloading ${state.modelTitle}: ${state.progressPercent}% ($progressLabel)")
                            b.tvOfflineModelBadge.setBadgeIfChanged(
                                "${state.progressPercent}%",
                                ContextCompat.getColor(requireContext(), R.color.accent_sapphire),
                                R.drawable.bg_jarvis_status_badge
                            )
                        }
                        is OfflineModelDownloadState.Extracting -> {
                            b.tvOfflineModelSubtitle.setTextIfChanged("Installing ${state.modelTitle}...")
                            b.tvOfflineModelBadge.setBadgeIfChanged(
                                "INSTALLING",
                                ContextCompat.getColor(requireContext(), R.color.accent_sapphire),
                                R.drawable.bg_jarvis_status_badge
                            )
                        }
                        is OfflineModelDownloadState.Ready -> {
                            b.tvOfflineModelSubtitle.setTextIfChanged("Installed: ${state.modelTitle} (${String.format("%.1f", state.diskSizeMb)} MB)")
                            b.tvOfflineModelBadge.setBadgeIfChanged(
                                "READY",
                                Color.parseColor("#10B981"),
                                R.drawable.bg_jarvis_status_badge_green
                            )
                        }
                        is OfflineModelDownloadState.Error -> {
                            b.tvOfflineModelSubtitle.setTextIfChanged("Download error: ${state.message} • Tap to retry")
                            b.tvOfflineModelBadge.setBadgeIfChanged(
                                "RETRY",
                                Color.parseColor("#EF4444"),
                                R.drawable.bg_jarvis_status_badge
                            )
                        }
                    }
                }
            }
        }
        var lastDashUiUpdateMs = 0L
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                CentralTaskStateManager.dashboardMetrics.collect {
                    if (isHidden || isSettingsScrolling) {
                        pendingFlowDashRefresh = true
                        hasPendingDeferredUiRefresh = true
                        return@collect
                    }
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastDashUiUpdateMs < 1200L) {
                        pendingFlowDashRefresh = true
                        hasPendingDeferredUiRefresh = true
                        return@collect
                    }
                    lastDashUiUpdateMs = now
                    pendingFlowDashRefresh = false
                    updatePendingQueueSummary()
                }
            }
        }
        var lastWakeUiUpdateMs = 0L
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                WakeWordRuntimeController.runtimeSnapshot.collect { snap ->
                    latestWakeSnapshot = snap
                    if (_binding == null || isHidden || isSettingsScrolling) {
                        hasPendingDeferredUiRefresh = true
                        return@collect
                    }
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastWakeUiUpdateMs < 1200L) {
                        hasPendingDeferredUiRefresh = true
                        return@collect
                    }
                    lastWakeUiUpdateMs = now
                    applyWakeSnapshot(snap)
                }
            }
        }
        var lastDiagnosticsUiUpdateMs = 0L
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.summaryFlow.collect { summary ->
                    latestDiagSummary = summary
                    if (_binding == null || isHidden || isSettingsScrolling) {
                        hasPendingDeferredUiRefresh = true
                        return@collect
                    }
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastDiagnosticsUiUpdateMs < 1500L) {
                        hasPendingDeferredUiRefresh = true
                        return@collect
                    }
                    lastDiagnosticsUiUpdateMs = now
                    applyDiagnosticsSummary(summary)
                }
            }
        }
        var lastWakeCallUiUpdateMs = 0L
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                com.jarvis.assistant.wake.WakeCallRecordingStore.summaryFlow.collect { summary ->
                    latestWakeCallSummary = summary
                    if (_binding == null || isHidden || isSettingsScrolling) {
                        hasPendingDeferredUiRefresh = true
                        return@collect
                    }
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastWakeCallUiUpdateMs < 1200L) {
                        hasPendingDeferredUiRefresh = true
                        return@collect
                    }
                    lastWakeCallUiUpdateMs = now
                    applyWakeCallSummary(summary)
                }
            }
        }
    }

    private fun setupClickListeners() {
        binding.btnUnifiedSetupHub.setOnClickListener {
            val main = activity as? com.jarvis.assistant.ui.home.MainActivity
            if (main != null) {
                main.openSetupCenterSheet(triggeredFromMic = false)
            } else {
                com.jarvis.assistant.ui.setup.SetupCenterBottomSheet
                    .newInstance(triggeredFromMic = false)
                    .show(parentFragmentManager, com.jarvis.assistant.ui.setup.SetupCenterBottomSheet.TAG)
            }
        }

        // Profile Card -> Change Name
        binding.cardProfile.setOnClickListener {
            showEditNameDialog()
        }

        // Voice Status Chip on Profile Card -> Opens Voice Enrollment
        binding.chipProfileVoiceStatus.setOnClickListener {
            startActivity(Intent(requireContext(), VoiceEnrollmentActivity::class.java))
        }

        // Section 1: AI & Voice Intelligence
        binding.rowOwnerVoice.setOnClickListener {
            startActivity(Intent(requireContext(), VoiceEnrollmentActivity::class.java))
        }

        binding.rowLanguage.setOnClickListener {
            showLanguageDialog()
        }

        binding.rowPersonaVoice.setOnClickListener {
            startActivity(Intent(requireContext(), PersonaActivity::class.java))
        }

        binding.switchSilentMode.setOnCheckedChangeListener { _, isChecked ->
            preferences.isSilentExecutionMode = isChecked
            val msg = if (isChecked) "Silent Execution Mode Enabled" else "Silent Execution Mode Disabled"
            Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
        }

        binding.switchStepByStepStatus.setOnCheckedChangeListener { _, isChecked ->
            preferences.isStepByStepStatusEnabled = isChecked
            val resId = if (isChecked) R.string.status_step_status_enabled_bn else R.string.status_step_status_disabled_bn
            Toast.makeText(requireContext(), getString(resId), Toast.LENGTH_SHORT).show()
        }

        binding.rowOfflineVoiceModel.setOnClickListener {
            showOfflineVoiceModelDialog()
        }

        binding.rowVadSensitivity.setOnClickListener {
            showVadSensitivityDialog()
        }

        binding.switchVadBargeIn.setOnCheckedChangeListener { _, isChecked ->
            preferences.vadBargeInEnabled = isChecked
            updateVadSubtitle()
            JarvisConversationService.updateVadConfig(preferences.vadSensitivity)
            Toast.makeText(
                requireContext(),
                if (isChecked) "VAD Interruption Enabled" else "VAD Interruption Paused",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.rowContinueListeningBg.setOnClickListener {
            showWakeWordDialog()
        }

        binding.rowWakeUpSensitivity.setOnClickListener {
            showWakeUpSensitivityDialog()
        }

        binding.rowDefaultAssistant.setOnClickListener {
            openDigitalAssistantSettingsDirectly()
        }

        binding.rowDefaultAssistant.setOnLongClickListener {
            showDefaultAssistantDialog()
            true
        }

        binding.rowBatteryUsageInfo.setOnClickListener {
            showBatteryUsageDialog()
        }

        binding.rowWakeDiagnostics.setOnClickListener {
            showWakeDiagnosticsDialog()
        }

        binding.rowWakeCallRecordings.setOnClickListener {
            startActivity(Intent(requireContext(), WakeCallRecordingsActivity::class.java))
        }

        binding.rowWakeReliabilityChecklist.setOnClickListener {
            startActivity(Intent(requireContext(), ReliabilityChecklistActivity::class.java))
        }

        binding.rowWakeWordTest.setOnClickListener {
            startActivity(Intent(requireContext(), WakeWordTestActivity::class.java))
        }

        // Section 2: System & Intelligence Data
        binding.rowDiagnosticSettings.setOnClickListener {
            startActivity(Intent(requireContext(), DiagnosticsActivity::class.java))
        }

        binding.rowSocialMediaData.setOnClickListener {
            startActivity(Intent(requireContext(), SocialMediaDataActivity::class.java))
        }

        binding.rowApiConnection.setOnClickListener {
            startActivity(Intent(requireContext(), ApiConnectionActivity::class.java))
        }

        binding.rowOfflineAiHub.setOnClickListener {
            com.jarvis.assistant.ui.offline.OfflineAiHubActivity.start(requireContext())
        }

        binding.rowMemory.setOnClickListener {
            startActivity(Intent(requireContext(), MemoryActivity::class.java))
        }

        binding.rowPermissions.setOnClickListener {
            startActivity(Intent(requireContext(), PermissionActivity::class.java))
        }

        binding.rowOverlayAvatars.setOnClickListener {
            startActivity(Intent(requireContext(), OverlayAvatarActivity::class.java))
        }

        binding.rowApplications.setOnClickListener {
            startActivity(Intent(requireContext(), HandsFreeActivity::class.java))
        }

        // Section 3: Appearance & Security
        binding.rowAppTheme.setOnClickListener {
            ThemeSelectionBottomSheet.newInstance().show(childFragmentManager, ThemeSelectionBottomSheet.TAG)
        }

        binding.switchEdgeLighting.setOnClickListener {
            val hasPerm = com.jarvis.assistant.util.PermissionHelper.hasOverlayPermission(requireContext())
            if (!hasPerm) {
                binding.switchEdgeLighting.isChecked = preferences.isEdgeLightingEnabled
                com.jarvis.assistant.util.PermissionHelper.requestOverlayPermission(requireContext())
            } else {
                val newState = binding.switchEdgeLighting.isChecked
                preferences.isEdgeLightingEnabled = newState
                binding.tvEdgeLightingStatus.text = if (newState) {
                    "Active outside app • Theme-reactive RGB flow"
                } else {
                    "Disabled • Tap to activate"
                }
            }
        }

        binding.rowEdgeLighting.setOnClickListener {
            val hasPerm = com.jarvis.assistant.util.PermissionHelper.hasOverlayPermission(requireContext())
            if (!hasPerm) {
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle("Display Over Other Apps Required")
                    .setMessage("To display the perimeter RGB border lighting outside of JARVIS, Android requires the 'Display over other apps' permission.")
                    .setPositiveButton("Grant Permission") { _, _ ->
                        com.jarvis.assistant.util.PermissionHelper.requestOverlayPermission(requireContext())
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            } else {
                EdgeLightingSettingsBottomSheet().show(parentFragmentManager, "edge_lighting_settings")
            }
        }

        binding.rowEdgeLighting.setOnLongClickListener {
            val overlay = com.jarvis.assistant.background.JarvisConversationService.getSystemEdgeLightingOverlay()
            if (overlay != null) {
                overlay.show()
                overlay.triggerNotificationSweep()
                Toast.makeText(requireContext(), "Testing RGB Perimeter Glow outside app...", Toast.LENGTH_SHORT).show()
                binding.root.postDelayed({ overlay.hide() }, 4000L)
            } else {
                Toast.makeText(requireContext(), "Edge lighting activates when you exit the app during a session", Toast.LENGTH_SHORT).show()
            }
            true
        }

        binding.rowPrivacyPolicy.setOnClickListener {
            startActivity(Intent(requireContext(), PrivacyShieldActivity::class.java))
        }

        binding.rowAppIdentity.setOnClickListener {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("JARVIS App Identity")
                .setMessage(com.jarvis.assistant.security.AppIdentityVerifier.report(requireContext()))
                .setPositiveButton("Close", null)
                .show()
        }


        // Section 4: Network & Automation Recovery
        binding.switchAutoRetry.setOnCheckedChangeListener { _, isChecked ->
            preferences.isAutoRetryEnabled = isChecked
        }

        binding.switchResumePending.setOnCheckedChangeListener { _, isChecked ->
            preferences.isResumePendingTasksEnabled = isChecked
            if (isChecked) {
                NetworkRecoveryManager.triggerManualResumeCheck()
            }
        }

        binding.rowRetryLimit.setOnClickListener {
            showRetryLimitDialog()
        }

        binding.rowRetryDelay.setOnClickListener {
            showRetryDelayDialog()
        }

        binding.switchWifiOnlyDownloads.setOnCheckedChangeListener { _, isChecked ->
            preferences.isWifiOnlyDownloadsEnabled = isChecked
        }

        binding.switchMobileDataAllowed.setOnCheckedChangeListener { _, isChecked ->
            preferences.isMobileDataAllowed = isChecked
            NetworkRecoveryManager.triggerManualResumeCheck()
        }

        binding.btnCancelPendingTasks.setOnClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                NetworkRecoveryManager.cancelAllPendingTasks()
                updatePendingQueueSummary()
                Toast.makeText(requireContext(), "All pending network tasks cancelled.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showRetryLimitDialog() {
        val limits = arrayOf("1 retry", "2 retries", "3 retries", "5 retries", "10 retries")
        val values = intArrayOf(1, 2, 3, 5, 10)
        val currentIdx = values.indexOf(preferences.retryLimit).let { if (it >= 0) it else 2 }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Automatic Retry Limit")
            .setSingleChoiceItems(limits, currentIdx) { dialog, which ->
                preferences.retryLimit = values[which]
                binding.tvRetryLimitValue.setTextIfChanged("Max ${preferences.retryLimit} automatic retries")
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showRetryDelayDialog() {
        val labels = arrayOf("2 seconds", "5 seconds", "10 seconds", "20 seconds", "30 seconds")
        val values = intArrayOf(2, 5, 10, 20, 30)
        val currentIdx = values.indexOf(preferences.retryDelaySec).let { if (it >= 0) it else 1 }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Base Retry Delay (Exponential Backoff)")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                preferences.retryDelaySec = values[which]
                binding.tvRetryDelayValue.setTextIfChanged("Base delay: ${preferences.retryDelaySec} seconds")
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showLanguageDialog() {
        val languages = GeminiConstants.SUPPORTED_LANGUAGES.toTypedArray()
        val currentIndex = languages.indexOfFirst { it.equals(preferences.language, ignoreCase = true) }.let { if (it >= 0) it else 0 }

        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Select Conversation Language")
            .setSingleChoiceItems(languages, currentIndex) { dialog, which ->
                val chosen = languages[which]
                preferences.language = chosen
                binding.tvCurrentLanguage.setTextIfChanged(chosen)
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showOfflineVoiceModelDialog() {
        val currentState = OfflineVoiceModelManager.state.value
        val appScope = JarvisApp.instance.appScope
        val ctx = requireContext()

        when (currentState) {
            is OfflineModelDownloadState.Downloading,
            is OfflineModelDownloadState.Extracting -> {
                MaterialAlertDialogBuilder(ctx)
                    .setTitle("Downloading Offline Wake-Word Model")
                    .setMessage("Downloading model for offline 'Hey Jarvis' detection (Banglish, Bengali & English). You can continue using Jarvis while it finishes in the background.")
                    .setPositiveButton("Keep Downloading", null)
                    .setNegativeButton("Cancel Download") { _, _ ->
                        OfflineVoiceModelManager.cancelDownload(ctx)
                    }
                    .show()
            }
            is OfflineModelDownloadState.Ready -> {
                val snap = WakeWordRuntimeController.runtimeSnapshot.value
                val micStatus = if (snap.isMicCapturingForWakeWord) "Capturing Offline Audio" else snap.state.label
                val serviceStatus = if (snap.isForegroundServiceActive) "Foreground Service Running" else "Standby"
                val assistantStatus = if (snap.isDefaultAssistant) "JARVIS Default" else "Not Default"
                val bgStatus = if (preferences.continueListeningWhenUiClosed) "Enabled" else "Disabled"
                MaterialAlertDialogBuilder(ctx)
                    .setTitle("Offline Wake-Word Model Ready")
                    .setMessage(
                        "Status: Offline Wake-Word Model Ready\n" +
                        "Active Pack: ${currentState.modelTitle}\n" +
                        "Disk Usage: ${String.format("%.1f", currentState.diskSizeMb)} MB\n" +
                        "Standby Mode: Offline Vosk PCM (Gemini API: None)\n" +
                        "Sensitivity: ${snap.sensitivityLabel}\n\n" +
                        "Supported Wake Phrase (Strict):\n" +
                        "• \"Hey Jarvis\" / \"Hei Jarvis\" (English & Banglish via South Asian EN acoustics)\n" +
                        "• \"হেই জার্ভিস\" (Bengali script speech matching)\n" +
                        "• Standalone \"Jarvis\" alone is ignored to prevent accidental wakes\n\n" +
                        "Runtime Diagnostics:\n" +
                        "• Model Status: Ready ($bgStatus in background)\n" +
                        "• Wake Up Detection: $bgStatus\n" +
                        "• Default Assistant: $assistantStatus\n" +
                        "• Microphone: $micStatus\n" +
                        "• Service: $serviceStatus"
                    )
                    .setPositiveButton("Close", null)
                    .setNeutralButton("Import Local") { _, _ ->
                        launchDirectLocalModelPicker()
                    }
                    .setNegativeButton("Delete Model") { _, _ ->
                        viewLifecycleOwner.lifecycleScope.launch {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                OfflineVoiceModelManager.deleteInstalledModel(ctx.applicationContext)
                                JarvisConversationService.restartWakeWordIfStandby()
                            }
                            if (isAdded) {
                                Toast.makeText(ctx, "Offline model removed.", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    .show()
            }
            else -> {
                showDownloadModelPicker(appScope)
            }
        }
    }

    private fun openDigitalAssistantSettingsDirectly() {
        val ctx = requireContext()
        val launchedAction = JarvisAssistantRoleManager.launchDirectAssistantSettings(ctx) { intent ->
            assistantRoleLauncher.launch(intent)
        }
        when (launchedAction) {
            android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS -> {
                Toast.makeText(
                    ctx,
                    "Tap 'Digital assistant app' and select JARVIS",
                    Toast.LENGTH_LONG
                ).show()
            }
            android.provider.Settings.ACTION_VOICE_INPUT_SETTINGS -> {
                Toast.makeText(
                    ctx,
                    "Select JARVIS as your Default digital assistant app",
                    Toast.LENGTH_SHORT
                ).show()
            }
            null -> {
                Toast.makeText(
                    ctx,
                    "Could not open Android Digital Assistant settings automatically",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun showDefaultAssistantDialog() {
        val ctx = context ?: return
        val appCtx = ctx.applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val roleStatus = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                JarvisAssistantRoleManager.inspectStatus(appCtx)
            }
            if (!isAdded) return@launch
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("Set as Digital Assistant")
                .setMessage(
                    "Current Status: ${roleStatus.summaryLabel}\n\n" +
                    "${roleStatus.guidanceText}\n\n" +
                    "Note: Selecting JARVIS as Default Digital Assistant lets Android bind VoiceInteractionService and respect keyguard/gesture invocations."
                )
                .setPositiveButton("Open Assistant Settings") { _, _ ->
                    openDigitalAssistantSettingsDirectly()
                }
                .setNegativeButton("Close", null)
                .show()
        }
    }

    private fun showBatteryUsageDialog() {
        val ctx = context ?: return
        val appCtx = ctx.applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val unrestricted = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                PermissionHelper.hasBatteryOptimizationPermission(appCtx)
            }
            if (!isAdded) return@launch
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("Battery Usage & Background Survival")
                .setMessage(
                    "Battery Optimization Status: ${if (unrestricted) "Unrestricted (Recommended)" else "Restricted / Optimized"}\n\n" +
                    "• Offline wake-word detection keeps a low-priority microphone foreground service active so \"Hey Jarvis\" works after closing the UI.\n" +
                    "• Android OEMs (Xiaomi, Samsung, Oppo, Vivo, Realme) may stop background services if battery optimization is enabled or if Force Stop is pressed in Android App Info.\n" +
                    "• Pressing Force Stop stops all services until you reopen JARVIS."
                )
                .setPositiveButton(if (unrestricted) "Battery Settings" else "Allow Unrestricted Battery") { _, _ ->
                    PermissionHelper.requestBatteryOptimization(requireContext())
                }
                .setNegativeButton("Close", null)
                .show()
        }
    }

    private fun showWakeDiagnosticsDialog() {
        val ctx = context ?: return
        val appCtx = ctx.applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val report = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                WakeWordRuntimeController.refreshStatus(appCtx)
                WakeWordRuntimeController.buildDiagnosticsReport()
            }
            if (!isAdded) return@launch
            val uiCtx = requireContext()
            val scroll = android.widget.ScrollView(uiCtx)
            val tv = android.widget.TextView(uiCtx).apply {
                text = report
                textSize = 11.5f
                typeface = android.graphics.Typeface.MONOSPACE
                setTextColor(ContextCompat.getColor(uiCtx, R.color.text_primary))
                val pad = (16 * resources.displayMetrics.density).toInt()
                setPadding(pad, pad, pad, pad)
                setTextIsSelectable(true)
            }
            scroll.addView(tv)
            MaterialAlertDialogBuilder(uiCtx)
                .setTitle("Wake-Word Runtime Diagnostics")
                .setView(scroll)
                .setPositiveButton("Close", null)
                .setNeutralButton("Copy Report") { _, _ ->
                    val cm = uiCtx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("JARVIS Wake Diagnostics", report))
                    Toast.makeText(uiCtx, "Diagnostics copied to clipboard", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Call Audio") { _, _ ->
                    startActivity(Intent(uiCtx, WakeCallRecordingsActivity::class.java))
                }
                .show()
        }
    }

    private fun showDownloadModelPicker(appScope: kotlinx.coroutines.CoroutineScope) {
        val ctx = requireContext()
        val specs = OfflineVoiceModelManager.availableModels
        val items = specs.map { "${it.title} (${it.sizeLabel})\n${it.subtitle}" }.toTypedArray()
        var selectedIndex = specs.indexOfFirst { it.id == preferences.offlineVoiceModelId }.let { if (it >= 0) it else 0 }

        MaterialAlertDialogBuilder(ctx)
            .setTitle("Offline Wake-Word Model")
            .setSingleChoiceItems(items, selectedIndex) { _, which ->
                selectedIndex = which
            }
            .setPositiveButton("Download") { _, _ ->
                val chosen: OfflineVoiceModelSpec = specs[selectedIndex]
                OfflineVoiceModelManager.downloadAndInstall(ctx, chosen, appScope) {
                    JarvisConversationService.restartWakeWordIfStandby()
                }
                Toast.makeText(ctx, "Downloading ${chosen.title}...", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Import Local") { _, _ ->
                launchDirectLocalModelPicker()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showVadSensitivityDialog() {
        val options = arrayOf("Low", "Normal", "High")
        val currentIdx = options.indexOfFirst { it.equals(preferences.vadSensitivity, ignoreCase = true) }.let { if (it >= 0) it else 1 }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("VAD Interruption Sensitivity")
            .setSingleChoiceItems(options, currentIdx) { dialog, which ->
                val chosen = options[which]
                preferences.vadSensitivity = chosen
                updateVadSubtitle()
                JarvisConversationService.updateVadConfig(chosen)
                dialog.dismiss()
                Toast.makeText(requireContext(), "VAD sensitivity set to $chosen", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showWakeUpSensitivityDialog() {
        val ctx = requireContext()
        val appCtx = ctx.applicationContext
        val modes = listOf(WakeSensitivity.LOW, WakeSensitivity.NORMAL, WakeSensitivity.HIGH)
        val labels = modes.map { "${it.prefValue} — ${it.description}" }.toTypedArray()
        val currentIdx = modes.indexOf(WakeSensitivity.fromPref(preferences.wakeUpSensitivity)).coerceAtLeast(1)

        MaterialAlertDialogBuilder(ctx)
            .setTitle("Wake Up Sensitivity")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                val chosen = modes[which]
                dialog.dismiss()
                viewLifecycleOwner.lifecycleScope.launch {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        WakeWordRuntimeController.updateWakeSensitivity(appCtx, chosen.prefValue)
                    }
                    if (isAdded && _binding != null) {
                        updateWakeSensitivityRow()
                        Toast.makeText(
                            requireContext(),
                            "Wake Up Sensitivity set to ${chosen.prefValue}",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showWakeWordDialog() {
        val english = WakeWordMatcher.ENGLISH_WAKE_PHRASES.joinToString(", ")
        val bengali = WakeWordMatcher.BENGALI_WAKE_PHRASES_DISPLAY.joinToString(", ")
        val banglish = WakeWordMatcher.BANGLISH_WAKE_PHRASES_DISPLAY.joinToString(", ")
        val snap = WakeWordRuntimeController.runtimeSnapshot.value

        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Wake Up Detection & Supported Phrases")
            .setMessage(
                "Status: ${snap.state.label} (${snap.sensitivityLabel} sensitivity)\n" +
                "Strict Wake Phrase: Say \"Hey Jarvis\" clearly to wake JARVIS. Standalone \"Jarvis\" and unrelated speech are ignored.\n\n" +
                "English:\n$english\n\n" +
                "Bengali:\n$bengali\n\n" +
                "Banglish:\n$banglish\n\n" +
                "Model & Local Import Notes:\n" +
                "• Download 'Banglish & South Asian English' (~36 MB) or tap 'Import Local' to load an existing Vosk .zip or folder from storage.\n" +
                "• Bengali script phrases match via transcript recognition while Banglish uses South Asian EN acoustics.\n" +
                "• Low-voice pickup uses adaptive preamp + AGC and responds immediately on \"Hey Jarvis\"."
            )
            .setPositiveButton("Got It", null)
            .setNeutralButton("Sensitivity") { _, _ ->
                showWakeUpSensitivityDialog()
            }
            .show()
    }

    private fun showAppAutomationDialog() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Autonomous App Automation")
            .setMessage("Jarvis is integrated with your device capabilities:\n\n• WhatsApp: Hands-free messaging & calls\n• YouTube: Search and playback automation\n• Phone Controls: Flashlight, Volume, Brightness, Bluetooth\n• Apps & Tools: Launch, search, and manage apps via voice")
            .setPositiveButton("Close", null)
            .show()
    }

    private fun showEditNameDialog() {
        val input = EditText(requireContext()).apply {
            setText(preferences.userName.ifBlank { "Sajjat Hossain" })
            setSelection(text.length)
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Operator Name")
            .setMessage("Enter the name Jarvis should use to address you:")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isNotBlank()) {
                    preferences.userName = newName
                    loadUserData()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openUrl(url: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(requireContext(), "Unable to open link", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroyView() {
        mainScrollHandler.removeCallbacks(scrollSettleRunnable)
        com.jarvis.assistant.ui.widget.ButterflyButtonEffect.setSessionIdlePaused(
            JarvisConversationService.isSessionOn.value
        )
        super.onDestroyView()
        _binding = null
    }
}
