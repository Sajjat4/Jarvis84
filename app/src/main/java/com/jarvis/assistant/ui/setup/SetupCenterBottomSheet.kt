package com.jarvis.assistant.ui.setup

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.audio.JarvisSoundEffects
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.data.preferences.GeminiApiKeyManager
import com.jarvis.assistant.databinding.SheetSetupCenterBinding
import com.jarvis.assistant.ui.home.MainActivity
import com.jarvis.assistant.ui.permission.PermissionActivity
import com.jarvis.assistant.ui.settings.ApiConnectionActivity
import com.jarvis.assistant.ui.widget.ButterflyButtonEffect
import com.jarvis.assistant.util.PermissionHelper

class SetupCenterBottomSheet : BottomSheetDialogFragment() {

    companion object {
        const val TAG = "SetupCenterBottomSheet"
        private const val ARG_TRIGGERED_FROM_MIC = "arg_triggered_from_mic"

        fun newInstance(triggeredFromMic: Boolean = false): SetupCenterBottomSheet {
            return SetupCenterBottomSheet().apply {
                arguments = Bundle().apply {
                    putBoolean(ARG_TRIGGERED_FROM_MIC, triggeredFromMic)
                }
            }
        }
    }

    private var _binding: SheetSetupCenterBinding? = null
    private val binding get() = _binding!!
    private val preferences by lazy { JarvisApp.instance.preferences }
    private val triggeredFromMic: Boolean
        get() = arguments?.getBoolean(ARG_TRIGGERED_FROM_MIC, false) == true

    private val micPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
            PermissionHelper.openAppSettings(requireContext())
        }
        refreshState()
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            PermissionHelper.openAppSettings(requireContext())
        }
        refreshState()
    }

    private val locationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshState()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = SheetSetupCenterBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onStart() {
        super.onStart()
        (dialog as? BottomSheetDialog)?.behavior?.apply {
            state = BottomSheetBehavior.STATE_EXPANDED
            skipCollapsed = true
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        ButterflyButtonEffect.attach(
            binding.btnSheetPrimaryAction,
            style = ButterflyButtonEffect.Style.HERO_CTA,
            cornerRadiusDp = 24f
        )

        if (triggeredFromMic) {
            binding.tvSetupSheetTitle.text = "Activate Microphone & API"
            binding.tvSetupSheetSubtitle.text =
                "Add your Gemini API key once to start voice conversation, or open API Settings"
        }

        binding.btnCloseSetupSheet.setOnClickListener { dismiss() }

        binding.btnSheetPasteApi.setOnClickListener {
            val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val pasted = cm?.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
            if (pasted.isBlank()) {
                Toast.makeText(requireContext(), "Clipboard is empty", Toast.LENGTH_SHORT).show()
            } else {
                val extracted = GeminiApiKeyManager.extractApiKeys(pasted).firstOrNull() ?: pasted
                binding.etSheetApiKey.setText(extracted)
                Toast.makeText(requireContext(), "API key pasted", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnSheetOpenApiSettings.setOnClickListener {
            dismiss()
            val main = activity as? MainActivity
            if (main != null) {
                main.openApiSettingsForMicSetup(triggeredFromMic)
            } else {
                startActivity(Intent(requireContext(), ApiConnectionActivity::class.java))
            }
        }

        binding.btnSheetAllPermissions.setOnClickListener {
            startActivity(Intent(requireContext(), PermissionActivity::class.java))
        }

        binding.btnSheetPrimaryAction.setOnClickListener {
            handlePrimaryAction()
        }

        refreshState()
    }

    override fun onResume() {
        super.onResume()
        refreshState()
    }

    private fun refreshState() {
        val b = _binding ?: return
        val ctx = context ?: return

        val keyPool = GeminiApiKeyManager.getPool(preferences)
        val activeKey = keyPool.getActiveKey().trim().ifBlank { preferences.apiKey.trim() }
        val activeEntry = keyPool.getActiveEntry()
        val liveErr = JarvisConversationService.liveError.value
        val isInvalidKey = liveErr?.errorCode == "API_KEY_INVALID"

        if (activeKey.isNotBlank() && b.etSheetApiKey.text.isNullOrBlank()) {
            b.etSheetApiKey.setText(activeKey)
        }

        when {
            isInvalidKey -> {
                b.tvSheetApiBadge.text = "INVALID KEY"
                b.tvSheetApiBadge.setTextColor(Color.parseColor("#EF4444"))
                b.tvSheetApiBadge.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
                b.tvSheetApiStatusDetail.text =
                    "Google rejected the current key. Paste a new Gemini key below or open API Settings."
            }
            activeKey.isNotBlank() -> {
                val masked = activeEntry?.maskedKey() ?: ("••••" + activeKey.takeLast(4))
                b.tvSheetApiBadge.text = "READY"
                b.tvSheetApiBadge.setTextColor(Color.parseColor("#10B981"))
                b.tvSheetApiBadge.setBackgroundResource(R.drawable.bg_jarvis_status_badge_green)
                b.tvSheetApiStatusDetail.text =
                    "Active key $masked • ${keyPool.getKeys().size.coerceAtLeast(1)} key(s) configured"
            }
            else -> {
                b.tvSheetApiBadge.text = "REQUIRED"
                b.tvSheetApiBadge.setTextColor(Color.parseColor("#F59E0B"))
                b.tvSheetApiBadge.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
                b.tvSheetApiStatusDetail.text =
                    "No Gemini API key configured yet. Paste your key below or tap Open API Settings."
            }
        }

        renderPermissionRows(ctx, b)

        b.btnSheetPrimaryAction.text = when {
            activeKey.isBlank() || isInvalidKey -> "Save Key & Activate Microphone"
            !PermissionHelper.hasRecordAudioPermission(ctx) ||
                !PermissionHelper.hasNotificationPermission(ctx) -> "Grant Mic & Activate Jarvis"
            triggeredFromMic -> "Start Microphone Now"
            else -> "Done & Close"
        }
    }

    private fun renderPermissionRows(ctx: Context, b: SheetSetupCenterBinding) {
        val list = b.llSheetPermissionsList
        list.removeAllViews()

        val items = listOf(
            PermItem(
                title = "Microphone",
                subtitle = "Required for voice & wake-word",
                granted = PermissionHelper.hasRecordAudioPermission(ctx),
                iconRes = R.drawable.ic_mic_jarvis
            ) {
                if (!PermissionHelper.hasRecordAudioPermission(ctx)) {
                    micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                } else {
                    PermissionHelper.openAppSettings(ctx)
                }
            },
            PermItem(
                title = "Notifications",
                subtitle = "Keeps live background session active",
                granted = PermissionHelper.hasNotificationPermission(ctx),
                iconRes = R.drawable.ic_nav_bell
            ) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    !PermissionHelper.hasNotificationPermission(ctx)
                ) {
                    notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    PermissionHelper.openAppSettings(ctx)
                }
            },
            PermItem(
                title = "Location",
                subtitle = "City name & live weather card on Home",
                granted = PermissionHelper.hasLocationPermission(ctx),
                iconRes = R.drawable.ic_weather_sun
            ) {
                if (!PermissionHelper.hasLocationPermission(ctx)) {
                    locationPermLauncher.launch(
                        arrayOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION
                        )
                    )
                } else {
                    PermissionHelper.openAppSettings(ctx)
                }
            },
            PermItem(
                title = "Accessibility Service",
                subtitle = "Hands-free tapping, typing & automation",
                granted = PermissionHelper.isAccessibilityServiceEnabled(ctx),
                iconRes = R.drawable.ic_checklist_tasks
            ) {
                PermissionHelper.openAccessibilitySettings(ctx)
            },
            PermItem(
                title = "Overlay & Battery",
                subtitle = "Floating avatar, edge glow & background survival",
                granted = PermissionHelper.hasOverlayPermission(ctx) &&
                    PermissionHelper.hasBatteryOptimizationPermission(ctx),
                iconRes = R.drawable.ic_settings_shield
            ) {
                if (!PermissionHelper.hasOverlayPermission(ctx)) {
                    PermissionHelper.requestOverlayPermission(ctx)
                } else {
                    PermissionHelper.requestBatteryOptimization(ctx)
                }
            }
        )

        val grantedCount = items.count { it.granted }
        b.tvSheetPermSummary.text = "$grantedCount/${items.size} ACTIVE"
        if (grantedCount == items.size) {
            b.tvSheetPermSummary.setTextColor(Color.parseColor("#10B981"))
            b.tvSheetPermSummary.setBackgroundResource(R.drawable.bg_jarvis_status_badge_green)
        } else {
            b.tvSheetPermSummary.setTextColor(Color.parseColor("#F59E0B"))
            b.tvSheetPermSummary.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
        }

        val primaryColor = resolveThemeColor(ctx, R.attr.themeTextPrimary, Color.WHITE)
        val mutedColor = resolveThemeColor(ctx, R.attr.themeTextMuted, Color.parseColor("#94A3B8"))
        val accentColor = resolveThemeColor(ctx, R.attr.themeAccent, Color.parseColor("#38BDF8"))
        val borderColor = resolveThemeColor(ctx, R.attr.themeCardBorder, Color.parseColor("#334155"))

        items.forEachIndexed { idx, item ->
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, dp(8))
            }

            val icon = ImageView(ctx).apply {
                setImageResource(item.iconRes)
                imageTintList = android.content.res.ColorStateList.valueOf(
                    if (item.granted) Color.parseColor("#10B981") else accentColor
                )
                setPadding(dp(8), dp(8), dp(8), dp(8))
                setBackgroundResource(R.drawable.bg_jarvis_icon_square)
                contentDescription = null
            }
            row.addView(icon, LinearLayout.LayoutParams(dp(36), dp(36)))

            val labels = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, dp(8), 0)
            }
            labels.addView(TextView(ctx).apply {
                text = item.title
                setTextColor(primaryColor)
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
            })
            labels.addView(TextView(ctx).apply {
                text = item.subtitle
                setTextColor(mutedColor)
                textSize = 11.5f
            })
            row.addView(labels, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            val btn = MaterialButton(
                ctx,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                text = if (item.granted) "Active ✓" else "Grant"
                isAllCaps = false
                textSize = 11.5f
                minimumHeight = dp(48)
                minHeight = dp(48)
                setPadding(dp(12), 0, dp(12), 0)
                setTextColor(if (item.granted) Color.parseColor("#10B981") else accentColor)
                strokeColor = android.content.res.ColorStateList.valueOf(
                    if (item.granted) Color.parseColor("#4410B981") else accentColor
                )
                setOnClickListener { item.onClick() }
            }
            row.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)))

            list.addView(row)

            if (idx < items.lastIndex) {
                list.addView(View(ctx).apply {
                    setBackgroundColor(borderColor)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        1
                    )
                })
            }
        }
    }

    private fun handlePrimaryAction() {
        val b = _binding ?: return
        val ctx = requireContext()
        val entered = b.etSheetApiKey.text?.toString()?.trim().orEmpty()
        val keyPool = GeminiApiKeyManager.getPool(preferences)
        val existingKey = keyPool.getActiveKey().trim().ifBlank { preferences.apiKey.trim() }
        val isInvalid = JarvisConversationService.liveError.value?.errorCode == "API_KEY_INVALID"

        if (entered.isNotBlank() && (entered != existingKey || isInvalid)) {
            val parsed = GeminiApiKeyManager.extractApiKeys(entered)
            if (parsed.isEmpty()) {
                Toast.makeText(ctx, "Please enter a valid Gemini API key", Toast.LENGTH_SHORT).show()
                return
            }
            try {
                keyPool.addKeys(parsed, activateFirstAdded = true)
                JarvisSoundEffects.playKeySwitchSound()
                JarvisConversationService.clearLiveError()
            } catch (e: IllegalStateException) {
                Toast.makeText(ctx, e.message ?: "Unable to save API key", Toast.LENGTH_LONG).show()
                return
            }
        }

        val finalKey = keyPool.getActiveKey().trim().ifBlank { preferences.apiKey.trim() }
        if (finalKey.isBlank()) {
            // If still blank, automatically open full API Connection Settings as fallback
            dismiss()
            (activity as? MainActivity)?.openApiSettingsForMicSetup(triggeredFromMic = true)
                ?: startActivity(Intent(ctx, ApiConnectionActivity::class.java))
            return
        }

        if (!PermissionHelper.hasRecordAudioPermission(ctx)) {
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }

        if (!PermissionHelper.hasNotificationPermission(ctx) &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }

        dismiss()
        if (triggeredFromMic) {
            (activity as? MainActivity)?.startVoiceSessionAfterSetup()
        }
    }

    private fun resolveThemeColor(context: Context, attr: Int, fallback: Int): Int {
        val tv = TypedValue()
        return if (context.theme.resolveAttribute(attr, tv, true) && tv.data != 0) tv.data else fallback
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDismiss(dialog: android.content.DialogInterface) {
        super.onDismiss(dialog)
        (activity as? MainActivity)?.refreshHomeSetupBadge()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private data class PermItem(
        val title: String,
        val subtitle: String,
        val granted: Boolean,
        val iconRes: Int,
        val onClick: () -> Unit
    )
}
