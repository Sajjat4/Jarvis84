package com.jarvis.assistant.ui.home

import android.Manifest
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.data.model.ConversationState
import com.jarvis.assistant.databinding.FragmentHomeBinding
import com.jarvis.assistant.ui.memory.MemoryActivity
import com.jarvis.assistant.util.LocationWeatherHelper
import com.jarvis.assistant.util.PermissionHelper
import android.content.res.ColorStateList
import androidx.core.content.ContextCompat
import com.jarvis.assistant.R
import com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager
import com.jarvis.assistant.automation.knowledge.LivingOrbState
import com.jarvis.assistant.automation.session.SessionStateManager
import com.jarvis.assistant.ui.orb.OrbHelper
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class HomeFragment : Fragment() {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!
    private val viewModel: MainViewModel get() = (requireActivity() as MainActivity).viewModel
    private val preferences by lazy { JarvisApp.instance.preferences }

    private var orbHelper: OrbHelper? = null
    private var greetingMotionAnimator: android.animation.ValueAnimator? = null
    private var lastDisplayedGreeting: String = ""
    private var isTimeReceiverRegistered = false
    @Volatile
    private var isHomeScrolling = false
    private var lastHomeScrollRescheduleMs = 0L
    private val homeScrollHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val homeScrollSettleRunnable = Runnable {
        isHomeScrolling = false
        if (_binding != null && isAdded && !isHidden && isResumed) {
            orbHelper?.setRenderActive(true)
        }
    }
    private val homeVoiceAnnouncer by lazy {
        com.jarvis.assistant.automation.BrowserVoiceAnnouncer(requireContext().applicationContext)
    }

    private val timeChangeReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            if (isAdded && _binding != null) {
                updateHomeHeaderAndVoiceStatus()
            }
        }
    }

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val fineGranted = permissions[Manifest.permission.ACCESS_FINE_LOCATION] == true
        val coarseGranted = permissions[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (fineGranted || coarseGranted) {
            fetchLiveWeather(forceRefresh = true)
        } else {
            val permanentlyDenied =
                !shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION) &&
                !shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_COARSE_LOCATION)
            binding.tvTemperature.text = "--°"
            binding.tvWeatherCondition.text = if (permanentlyDenied) {
                "Location Blocked in Settings"
            } else {
                "Location Permission Needed"
            }
            binding.tvWeatherDetails.text = if (permanentlyDenied) {
                "Tap here to open Permissions & allow location"
            } else {
                "Tap here to grant location for live local weather"
            }
        }
        refreshSetupHubBadge()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        applyHomeThemeStyling()

        val baseScrollTop = binding.scrollHomeContent.paddingTop
        val baseScrollBottom = binding.scrollHomeContent.paddingBottom
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.scrollHomeContent) { v, insets ->
            val topInset = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.statusBars() or
                    androidx.core.view.WindowInsetsCompat.Type.displayCutout()
            ).top
            val navBottom = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.navigationBars()
            ).bottom
            val targetTop = baseScrollTop + topInset
            val targetBottom = baseScrollBottom + navBottom
            if (v.paddingTop != targetTop || v.paddingBottom != targetBottom) {
                v.setPadding(v.paddingLeft, targetTop, v.paddingRight, targetBottom)
            }
            insets
        }
        androidx.core.view.ViewCompat.requestApplyInsets(binding.scrollHomeContent)

        // Top Navigation & Unified Setup Hub
        binding.btnSetupHub.setOnClickListener {
            (activity as? MainActivity)?.openSetupCenterSheet(triggeredFromMic = false)
        }

        binding.btnTopWebStudio.setOnClickListener {
            com.jarvis.assistant.browser.JarvisBrowserActivity.start(requireContext())
        }

        binding.layoutTitle.setOnClickListener {
            onGreetingHeaderTapped()
        }

        binding.btnTopVideoStudio.setOnClickListener {
            com.jarvis.assistant.ui.video.VideoCreationStudioActivity.start(requireContext())
        }

        val isObsidian = preferences.appTheme == "dark"
        val cardPalette = if (isObsidian) {
            com.jarvis.assistant.ui.widget.ButterflyButtonEffect.Palette.OBSIDIAN_AMBER
        } else {
            com.jarvis.assistant.ui.widget.ButterflyButtonEffect.Palette.THEME_DEFAULT
        }

        // Premium Butterfly Effects on primary action buttons & glass cards
        com.jarvis.assistant.ui.widget.ButterflyButtonEffect.attach(
            binding.btnSetupHub,
            style = com.jarvis.assistant.ui.widget.ButterflyButtonEffect.Style.GLASS_CARD,
            cornerRadiusDp = 20f,
            palette = cardPalette
        )
        com.jarvis.assistant.ui.widget.ButterflyButtonEffect.attach(
            binding.btnTopWebStudio,
            style = com.jarvis.assistant.ui.widget.ButterflyButtonEffect.Style.GLASS_CARD,
            cornerRadiusDp = 24f,
            palette = cardPalette
        )
        com.jarvis.assistant.ui.widget.ButterflyButtonEffect.attach(
            binding.btnTopVideoStudio,
            style = com.jarvis.assistant.ui.widget.ButterflyButtonEffect.Style.GLASS_CARD,
            cornerRadiusDp = 24f,
            palette = cardPalette
        )
        com.jarvis.assistant.ui.widget.ButterflyButtonEffect.attach(
            binding.btnFixLiveError,
            style = com.jarvis.assistant.ui.widget.ButterflyButtonEffect.Style.HERO_CTA,
            cornerRadiusDp = 24f,
            palette = cardPalette
        )
        com.jarvis.assistant.ui.widget.ButterflyButtonEffect.attach(
            binding.cardWeather,
            style = com.jarvis.assistant.ui.widget.ButterflyButtonEffect.Style.GLASS_CARD,
            cornerRadiusDp = 22f,
            palette = cardPalette
        )
        com.jarvis.assistant.ui.widget.ButterflyButtonEffect.attach(
            binding.btnScreenShareQuick,
            style = com.jarvis.assistant.ui.widget.ButterflyButtonEffect.Style.GLASS_CARD,
            cornerRadiusDp = 22f,
            palette = cardPalette
        )
        com.jarvis.assistant.ui.widget.ButterflyButtonEffect.attach(
            binding.btnSavedMemories,
            style = com.jarvis.assistant.ui.widget.ButterflyButtonEffect.Style.GLASS_CARD,
            cornerRadiusDp = 22f,
            palette = cardPalette
        )
        com.jarvis.assistant.ui.widget.ButterflyButtonEffect.attach(
            binding.btnConversationLanguageQuick,
            style = com.jarvis.assistant.ui.widget.ButterflyButtonEffect.Style.GLASS_CARD,
            cornerRadiusDp = 22f,
            palette = cardPalette
        )

        binding.scrollHomeContent.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (isHomeScrolling) {
                        com.jarvis.assistant.ui.widget.ButterflyButtonEffect.notifyScrollActivity()
                    }
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    if (isHomeScrolling) {
                        com.jarvis.assistant.ui.widget.ButterflyButtonEffect.notifyScrollActivity()
                        homeScrollHandler.removeCallbacks(homeScrollSettleRunnable)
                        homeScrollHandler.postDelayed(homeScrollSettleRunnable, 220L)
                    }
                }
            }
            false
        }

        binding.scrollHomeContent.setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
            if (scrollY == oldScrollY) return@setOnScrollChangeListener
            if (!isHomeScrolling) {
                isHomeScrolling = true
                orbHelper?.setRenderActive(false)
            }
            com.jarvis.assistant.ui.widget.ButterflyButtonEffect.notifyScrollActivity()
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastHomeScrollRescheduleMs >= 60L) {
                lastHomeScrollRescheduleMs = now
                homeScrollHandler.removeCallbacks(homeScrollSettleRunnable)
                homeScrollHandler.postDelayed(homeScrollSettleRunnable, 240L)
            }
        }

        binding.btnDismissLiveError.setOnClickListener {
            hideLiveErrorOverlay {
                viewModel.clearLiveError()
            }
        }

        setupOrbWebView()

        binding.btnKnowledgeLayers.setOnClickListener {
            KnowledgeGraphBottomSheet.show(requireContext())
        }

        // Action Buttons
        binding.btnScreenShareQuick.setOnClickListener {
            (activity as? MainActivity)?.toggleScreenShare()
        }

        binding.btnSavedMemories.setOnClickListener {
            startActivity(Intent(requireContext(), MemoryActivity::class.java))
        }

        binding.btnConversationLanguageQuick.setOnClickListener {
            showLanguageDialog()
        }

        // Weather Card Click -> Refresh or Request Permission without jarring auto-popups
        binding.cardWeather.setOnClickListener {
            if (!PermissionHelper.hasLocationPermission(requireContext())) {
                locationPermissionLauncher.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    )
                )
            } else {
                fetchLiveWeather(forceRefresh = true)
            }
        }

        updateHomeHeaderAndVoiceStatus()
        refreshSetupHubBadge()
        observeViewModel()
        checkLocationAndFetchWeather()
    }

    private fun setupOrbWebView() {
        val helper = OrbHelper(
            webView = binding.orbWebView,
            listener = object : OrbHelper.OrbControllerListener {
                override fun onOrbTapped() {
                    (activity as? MainActivity)?.openStatusSheet()
                }

                override fun onOrbLongPressed() {
                    (activity as? MainActivity)?.handleHoldMicOrOrb()
                }
            }
        )
        orbHelper = helper
        binding.orbWebView.postOnAnimationDelayed({
            if (_binding == null || !isAdded || orbHelper !== helper) return@postOnAnimationDelayed
            helper.setup(
                initialThemeKey = preferences.appTheme,
                initialCustomHex = preferences.customThemeColor
            )
            helper.updateLivingState(SessionStateManager.livingOrbState.value)
            helper.updateKnowledgeGraph(KnowledgeGraphManager.snapshot.value)
        }, 60L)
    }

    fun setOrbState(state: String) {
        orbHelper?.setStateKey(state)
    }

    fun setOrbTheme(themeKey: String, customHex: String?) {
        orbHelper?.setTheme(themeKey, customHex)
    }

    private fun pushExternalAudio(amp: Float, bass: Float, high: Float) {
        if (isHomeScrolling) return
        orbHelper?.pushAudioFrequency(amp, bass, high)
    }

    private fun resolveAttrColor(attr: Int, fallback: Int): Int {
        val tv = android.util.TypedValue()
        return if (requireContext().theme.resolveAttribute(attr, tv, true) && tv.data != 0) tv.data else fallback
    }

    private fun resolveAttrDrawableRes(attr: Int, fallbackRes: Int): Int {
        val tv = android.util.TypedValue()
        return if (requireContext().theme.resolveAttribute(attr, tv, true) && tv.resourceId != 0) tv.resourceId else fallbackRes
    }

    private fun applyHomeThemeStyling() {
        val b = _binding ?: return
        val themeKey = preferences.appTheme
        val isObsidian = themeKey == "dark"
        val isDarkCanvas = when (themeKey) {
            "dark", "red" -> true
            "custom" -> {
                val parsed = try { Color.parseColor(preferences.customThemeColor) } catch (_: Exception) { Color.BLACK }
                !com.jarvis.assistant.util.ThemeManager.isLight(parsed)
            }
            else -> false
        }

        if (isObsidian) {
            b.root.setBackgroundColor(Color.BLACK)
            b.homeAmbientBackground.visibility = View.VISIBLE
            b.orbHaloRing.visibility = View.GONE
            b.glowOrbTopRight.setBackgroundResource(R.drawable.bg_home_glow_amber_top)
            b.glowOrbCenterLeft.setBackgroundResource(R.drawable.bg_home_glow_indigo_left)
            b.glowOrbBottom.setBackgroundResource(R.drawable.bg_home_glow_copper_bottom)

            b.layoutSetupHubPill.setBackgroundResource(R.drawable.bg_home_setup_capsule)
            b.ivSetupHubShield.imageTintList = ColorStateList.valueOf(Color.parseColor("#F5F5F7"))
            b.tvSetupHubLabel.setTextColor(Color.WHITE)

            applyJarvisWordmarkGradient(b.tvHeaderJarvisLogo, isObsidian = true)
            b.btnTopWebStudio.setBackgroundResource(R.drawable.bg_home_top_action_squircle)
            b.btnTopWebStudio.imageTintList = ColorStateList.valueOf(Color.parseColor("#E2E8F0"))
            b.btnTopVideoStudio.setBackgroundResource(R.drawable.bg_home_top_action_squircle)
            b.btnTopVideoStudio.imageTintList = ColorStateList.valueOf(Color.parseColor("#E2E8F0"))

            b.tvGreeting.setTextColor(Color.WHITE)
            b.tvGreetingSubtext.setTextColor(Color.parseColor("#9CA3AF"))
            b.layoutTimePhaseBadge.setBackgroundResource(R.drawable.bg_home_status_pill)
            b.tvLiveClock.setTextColor(Color.WHITE)
            b.tvTimePhaseTag.setTextColor(Color.parseColor("#9CA3AF"))

            b.layoutKnowledgePill.setBackgroundResource(R.drawable.bg_home_status_pill)
            b.ivKnowledgeIcon.imageTintList = ColorStateList.valueOf(Color.parseColor("#D1D1D6"))
            b.tvKnowledgeLayerCount.setTextColor(Color.WHITE)

            b.layoutStatusPill.setBackgroundResource(R.drawable.bg_home_status_pill)
            b.tvHoldHint.setTextColor(Color.parseColor("#8E8E93"))

            b.cardWeather.setBackgroundResource(R.drawable.bg_home_glass_card)
            b.tvTemperature.setTextColor(Color.WHITE)
            b.tvWeatherCondition.setTextColor(Color.WHITE)
            b.tvWeatherDetails.setTextColor(Color.parseColor("#8E8E93"))
            b.badgeWeatherIcon.setBackgroundResource(R.drawable.bg_home_icon_badge_amber)
            b.ivWeatherIcon.imageTintList = ColorStateList.valueOf(Color.parseColor("#FBBF24"))

            b.btnScreenShareQuick.setBackgroundResource(R.drawable.bg_home_quick_tile)
            b.btnSavedMemories.setBackgroundResource(R.drawable.bg_home_quick_tile)
            b.btnConversationLanguageQuick.setBackgroundResource(R.drawable.bg_home_quick_tile)
            b.badgeScreenShareIcon.setBackgroundResource(R.drawable.bg_home_icon_badge_amber)
            b.badgeMemoriesIcon.setBackgroundResource(R.drawable.bg_home_icon_badge_amber)
            b.badgeLanguageIcon.setBackgroundResource(R.drawable.bg_home_icon_badge_amber)

            val iconWhite = ColorStateList.valueOf(Color.parseColor("#F5F5F7"))
            b.ivScreenShareIcon.imageTintList = iconWhite
            b.ivMemoriesIcon.imageTintList = iconWhite
            b.ivLanguageIcon.imageTintList = iconWhite

            val mutedApple = Color.parseColor("#8E8E93")
            b.tvScreenShareTitle.setTextColor(Color.WHITE)
            b.tvMemoriesTitle.setTextColor(Color.WHITE)
            b.tvLanguageTitle.setTextColor(Color.WHITE)
            b.tvMemoriesSubtitle.setTextColor(mutedApple)
            b.tvQuickLanguageStatus.setTextColor(mutedApple)

            b.btnFixLiveError.setBackgroundResource(R.drawable.bg_home_amber_cta_pill)
        } else {
            com.jarvis.assistant.util.ThemeManager.applyDynamicBackground(b.root)
            b.homeAmbientBackground.visibility = View.GONE
            b.orbHaloRing.visibility = if (isDarkCanvas) View.GONE else View.VISIBLE
            b.glowOrbTopRight.setBackgroundResource(resolveAttrDrawableRes(R.attr.themeGlowBlob1, R.drawable.bg_liquid_glow_light_1))
            b.glowOrbCenterLeft.setBackgroundResource(resolveAttrDrawableRes(R.attr.themeGlowBlob2, R.drawable.bg_liquid_glow_light_2))
            b.glowOrbBottom.setBackgroundResource(resolveAttrDrawableRes(R.attr.themeGlowBlob3, R.drawable.bg_liquid_glow_light_3))

            val primaryText = resolveAttrColor(R.attr.themeTextPrimary, Color.WHITE)
            val mutedText = resolveAttrColor(R.attr.themeTextMuted, ContextCompat.getColor(requireContext(), R.color.text_subtle))
            val accentColor = resolveAttrColor(R.attr.themeAccent, ContextCompat.getColor(requireContext(), R.color.accent_sapphire))

            b.layoutSetupHubPill.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
            b.ivSetupHubShield.imageTintList = ColorStateList.valueOf(accentColor)
            b.tvSetupHubLabel.setTextColor(primaryText)

            applyJarvisWordmarkGradient(b.tvHeaderJarvisLogo, isObsidian = false)
            b.btnTopWebStudio.setBackgroundResource(R.drawable.bg_jarvis_icon_square)
            b.btnTopWebStudio.imageTintList = ColorStateList.valueOf(accentColor)
            b.btnTopVideoStudio.setBackgroundResource(R.drawable.bg_jarvis_icon_square)
            b.btnTopVideoStudio.imageTintList = ColorStateList.valueOf(accentColor)

            b.tvGreeting.setTextColor(primaryText)
            b.tvGreetingSubtext.setTextColor(mutedText)
            b.layoutTimePhaseBadge.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
            b.tvLiveClock.setTextColor(primaryText)
            b.tvTimePhaseTag.setTextColor(mutedText)

            b.layoutKnowledgePill.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
            b.ivKnowledgeIcon.imageTintList = ColorStateList.valueOf(accentColor)
            b.tvKnowledgeLayerCount.setTextColor(primaryText)

            b.layoutStatusPill.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
            b.tvHoldHint.setTextColor(mutedText)

            b.cardWeather.setBackgroundResource(R.drawable.bg_jarvis_action_card)
            b.tvTemperature.setTextColor(primaryText)
            b.tvWeatherCondition.setTextColor(primaryText)
            b.tvWeatherDetails.setTextColor(mutedText)
            b.badgeWeatherIcon.background = null
            b.ivWeatherIcon.imageTintList = ColorStateList.valueOf(accentColor)

            b.btnScreenShareQuick.setBackgroundResource(R.drawable.bg_jarvis_action_card)
            b.btnSavedMemories.setBackgroundResource(R.drawable.bg_jarvis_action_card)
            b.btnConversationLanguageQuick.setBackgroundResource(R.drawable.bg_jarvis_action_card)
            b.badgeScreenShareIcon.background = null
            b.badgeMemoriesIcon.background = null
            b.badgeLanguageIcon.background = null

            val accentTint = ColorStateList.valueOf(accentColor)
            b.ivScreenShareIcon.imageTintList = accentTint
            b.ivMemoriesIcon.imageTintList = accentTint
            b.ivLanguageIcon.imageTintList = accentTint

            b.tvScreenShareTitle.setTextColor(primaryText)
            b.tvMemoriesTitle.setTextColor(primaryText)
            b.tvLanguageTitle.setTextColor(primaryText)
            b.tvMemoriesSubtitle.setTextColor(mutedText)
            b.tvQuickLanguageStatus.setTextColor(mutedText)

            b.btnFixLiveError.setBackgroundResource(R.drawable.bg_jarvis_pill_button)
        }
    }

    private fun applyJarvisWordmarkGradient(tv: android.widget.TextView, isObsidian: Boolean) {
        val colors = if (isObsidian) {
            intArrayOf(
                Color.parseColor("#38BDF8"),
                Color.parseColor("#818CF8"),
                Color.parseColor("#C084FC")
            )
        } else {
            intArrayOf(
                Color.parseColor("#2563EB"),
                Color.parseColor("#7C3AED"),
                Color.parseColor("#EC4899")
            )
        }
        val applyShader = {
            if (_binding != null && tv.width > 0) {
                val textWidth = tv.paint.measureText(tv.text.toString()).coerceAtLeast(1f)
                val startX = ((tv.width - textWidth) / 2f).coerceAtLeast(0f)
                val endX = (startX + textWidth).coerceAtMost(tv.width.toFloat())
                tv.paint.shader = android.graphics.LinearGradient(
                    startX, 0f, endX, 0f,
                    colors,
                    null,
                    android.graphics.Shader.TileMode.CLAMP
                )
                tv.setTextColor(Color.WHITE)
                tv.invalidate()
            }
        }
        if (tv.width > 0) {
            applyShader()
        } else {
            tv.post { applyShader() }
        }
    }

    override fun onStart() {
        super.onStart()
        registerRealTimeClockReceiver()
        updateHomeHeaderAndVoiceStatus()
    }

    override fun onStop() {
        unregisterRealTimeClockReceiver()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        applyHomeThemeStyling()
        orbHelper?.onResume()

        // Sync theme with settings
        setOrbTheme(preferences.appTheme, preferences.customThemeColor)
        updateHomeHeaderAndVoiceStatus()
        refreshSetupHubBadge()

        if (PermissionHelper.hasLocationPermission(requireContext())) {
            fetchLiveWeather(forceRefresh = false)
        } else {
            showLocationPermissionNeededState()
        }
    }

    override fun onPause() {
        super.onPause()
        orbHelper?.onPause()
    }

    private fun registerRealTimeClockReceiver() {
        if (isTimeReceiverRegistered) return
        val filter = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_DATE_CHANGED)
        }
        runCatching {
            androidx.core.content.ContextCompat.registerReceiver(
                requireContext(),
                timeChangeReceiver,
                filter,
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
            )
            isTimeReceiverRegistered = true
        }
    }

    private fun unregisterRealTimeClockReceiver() {
        if (!isTimeReceiverRegistered) return
        runCatching {
            requireContext().unregisterReceiver(timeChangeReceiver)
        }
        isTimeReceiverRegistered = false
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && _binding != null) {
            binding.root.visibility = View.VISIBLE
            binding.orbWebView.visibility = View.VISIBLE
            orbHelper?.onResume()
            applyHomeThemeStyling()
            setOrbTheme(preferences.appTheme, preferences.customThemeColor)
            updateHomeHeaderAndVoiceStatus()
            refreshSetupHubBadge()
        } else if (hidden && _binding != null) {
            // Keep WebView GL surface warm via INVISIBLE and suspend only the JS loop so other orbs never hang
            orbHelper?.setRenderActive(false)
            binding.root.visibility = View.INVISIBLE
        }
    }

    private fun checkLocationAndFetchWeather() {
        if (PermissionHelper.hasLocationPermission(requireContext())) {
            fetchLiveWeather(forceRefresh = false)
        } else {
            showLocationPermissionNeededState()
        }
    }

    private fun showLocationPermissionNeededState() {
        if (_binding == null) return
        binding.tvTemperature.text = "--°"
        binding.tvWeatherCondition.text = "Enable Location for Weather"
        binding.tvWeatherDetails.text = "Tap to allow location & show live forecast"
    }

    private fun fetchLiveWeather(forceRefresh: Boolean = false) {
        val cached = LocationWeatherHelper.getCachedWeatherIfFresh()
        if (cached != null && !forceRefresh) {
            binding.tvTemperature.text = cached.temperature
            binding.tvWeatherCondition.text = cached.condition
            binding.tvWeatherDetails.text = cached.details
            binding.ivWeatherIcon.setImageResource(cached.iconResId)
            preferences.userLocation = cached.cityName
            return
        }
        binding.tvWeatherCondition.text = "Updating Weather…"
        binding.tvWeatherDetails.text = "Reading GPS & local forecast…"
        viewLifecycleOwner.lifecycleScope.launch {
            val weather = LocationWeatherHelper.fetchWeather(requireContext(), forceRefresh = forceRefresh)
            if (_binding != null && weather != null) {
                binding.tvTemperature.text = weather.temperature
                binding.tvWeatherCondition.text = weather.condition
                binding.tvWeatherDetails.text = weather.details
                binding.ivWeatherIcon.setImageResource(weather.iconResId)
                // Keep Jarvis's context aligned with the city shown on Home.
                preferences.userLocation = weather.cityName
            } else if (_binding != null) {
                binding.tvWeatherCondition.text = "Weather Unavailable"
                binding.tvWeatherDetails.text = "Check GPS or internet • Tap to retry"
            }
        }
    }

    fun refreshSetupHubBadge() {
        val b = _binding ?: return
        val ctx = context ?: return
        val keyPool = com.jarvis.assistant.data.preferences.GeminiApiKeyManager.getPool(preferences)
        val hasApiKey = keyPool.getActiveKey().trim().ifBlank { preferences.apiKey.trim() }.isNotBlank()
        val hasMic = PermissionHelper.hasRecordAudioPermission(ctx)
        val hasNotif = PermissionHelper.hasNotificationPermission(ctx)
        val missingCount = listOf(!hasApiKey, !hasMic, !hasNotif).count { it }

        if (missingCount == 0) {
            b.tvSetupHubLabel.text = "READY"
            b.dotSetupHubStatus.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#10B981"))
        } else {
            b.tvSetupHubLabel.text = if (!hasApiKey) "API KEY" else "SETUP • $missingCount"
            b.dotSetupHubStatus.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#38BDF8"))
        }
    }

    private fun updateHomeHeaderAndVoiceStatus() {
        if (_binding == null) return
        val userName = preferences.userName.ifBlank { "Sajjat Hossain" }
        val now = java.util.Calendar.getInstance()
        val hour = now.get(java.util.Calendar.HOUR_OF_DAY)
        val greeting = HomeGreetingFormatter.formatTimeGreetingHeader(hour, userName)
        val subtitle = HomeGreetingFormatter.getCompanionStatusSubtitle(hour)
        val phase = HomeGreetingFormatter.resolvePhase(hour)

        if (lastDisplayedGreeting != greeting) {
            lastDisplayedGreeting = greeting
            binding.tvGreeting.alpha = 0f
            binding.tvGreeting.translationY = -dp(4).toFloat()
            binding.tvGreeting.text = greeting
            binding.tvGreeting.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(280L)
                .start()
        }
        val mutedColor = if (preferences.appTheme == "dark") {
            Color.parseColor("#9CA3AF")
        } else {
            resolveAttrColor(R.attr.themeTextMuted, ContextCompat.getColor(requireContext(), R.color.text_subtle))
        }
        binding.tvGreetingSubtext.setTextColor(mutedColor)
        binding.tvGreetingSubtext.text = subtitle
        binding.tvLiveClock.text = HomeGreetingFormatter.formatLiveClock(now)
        binding.tvTimePhaseTag.text = HomeGreetingFormatter.getPhaseBadgeLabel(hour)

        val (phaseIconRes, phaseTintHex) = when (phase) {
            TimeOfDayPhase.EARLY_MORNING -> R.drawable.ic_weather_sun to "#FBBF24"
            TimeOfDayPhase.MORNING -> R.drawable.ic_weather_sun to "#FACC15"
            TimeOfDayPhase.NOON -> R.drawable.ic_weather_sun to "#38BDF8"
            TimeOfDayPhase.AFTERNOON -> R.drawable.ic_weather_sun to "#FB923C"
            TimeOfDayPhase.EVENING -> R.drawable.ic_weather_moon to "#818CF8"
            TimeOfDayPhase.NIGHT -> R.drawable.ic_weather_moon to "#A78BFA"
        }
        binding.ivTimePhaseIcon.setImageResource(phaseIconRes)
        binding.ivTimePhaseIcon.imageTintList = ColorStateList.valueOf(Color.parseColor(phaseTintHex))
        binding.layoutTitle.translationY = 0f

        val currentLang = preferences.language.ifBlank { "Auto" }
        binding.tvQuickLanguageStatus.text = if (currentLang.contains("Auto", ignoreCase = true)) "Auto" else currentLang
    }

    private fun onGreetingHeaderTapped() {
        val b = _binding ?: return
        if (!preferences.isReduceMotionEnabled) {
            b.layoutTitle.animate().cancel()
            b.layoutTitle.scaleX = 0.97f
            b.layoutTitle.scaleY = 0.97f
            b.layoutTitle.animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(180L)
                .start()
        }
        updateHomeHeaderAndVoiceStatus()

        val now = java.util.Calendar.getInstance()
        val userName = preferences.userName.ifBlank { "Sajjat Hossain" }
        val weatherSummary = listOf(b.tvTemperature.text?.toString(), b.tvWeatherCondition.text?.toString())
            .filter { !it.isNullOrBlank() && !it.contains("--") && !it.contains("Enable") }
            .joinToString(", ")
            .takeIf { it.isNotBlank() }
        val briefingText = HomeGreetingFormatter.buildInteractiveBriefing(now, userName, weatherSummary)
        val dateHeader = "${HomeGreetingFormatter.formatLiveDate(now)} • ${HomeGreetingFormatter.formatLiveClock(now)}"

        com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
            .setTitle(dateHeader)
            .setMessage(briefingText)
            .setPositiveButton("Speak Briefing") { _, _ ->
                homeVoiceAnnouncer.speak(
                    text = briefingText,
                    type = com.jarvis.assistant.automation.voice.VoiceResponseType.COMPLETION,
                    taskId = "home_briefing"
                )
            }
            .setNeutralButton("Smart Browser") { _, _ ->
                com.jarvis.assistant.browser.JarvisBrowserActivity.start(requireContext())
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showLanguageDialog() {
        val languages = com.jarvis.assistant.data.model.GeminiConstants.SUPPORTED_LANGUAGES.toTypedArray()
        val currentLang = preferences.language
        val currentIndex = languages.indexOfFirst { it.equals(currentLang, ignoreCase = true) }.let { if (it >= 0) it else 0 }

        com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
            .setTitle("Select Conversation Language")
            .setSingleChoiceItems(languages, currentIndex) { dialog, which ->
                val chosen = languages[which]
                preferences.language = chosen
                binding.tvQuickLanguageStatus.text = chosen
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun observeViewModel() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    while (true) {
                        if (!isHidden && isAdded && _binding != null) {
                            updateHomeHeaderAndVoiceStatus()
                        }
                        kotlinx.coroutines.delay(30_000L)
                    }
                }
                launch {
                    com.jarvis.assistant.data.preferences.GeminiApiKeyManager.getPool(preferences)
                        .switchEvents.collect { event ->
                            if (!isHidden && isAdded && _binding != null) {
                                binding.tvGreetingSubtext.text = "API switched → ${event.toLabel} (${event.toMaskedKey})"
                                binding.tvGreetingSubtext.setTextColor(Color.parseColor("#38BDF8"))
                                if (!preferences.isReduceMotionEnabled) {
                                    binding.layoutTitle.animate().cancel()
                                    binding.layoutTitle.scaleX = 1.04f
                                    binding.layoutTitle.scaleY = 1.04f
                                    binding.layoutTitle.animate()
                                        .scaleX(1f)
                                        .scaleY(1f)
                                        .setDuration(320L)
                                        .start()
                                }
                                kotlinx.coroutines.delay(4000L)
                                updateHomeHeaderAndVoiceStatus()
                            }
                        }
                }
                launch {
                    val screenCapture = com.jarvis.assistant.vision.ScreenCaptureManager.getInstance()
                    combine(screenCapture.isSharing, screenCapture.hasReceivedFrame) { sharing, hasFrame -> sharing to hasFrame }
                        .collect { (sharing, hasFrame) ->
                        if (isHidden || !isAdded || _binding == null) return@collect
                        binding.tvQuickScreenShareStatus.text = when {
                            !sharing -> "Share"
                            !hasFrame -> "Starting…"
                            else -> "Stop sharing"
                        }
                        val inactiveSubtitleColor = if (preferences.appTheme == "dark") {
                            Color.parseColor("#8E8E93")
                        } else {
                            resolveAttrColor(R.attr.themeTextMuted, ContextCompat.getColor(requireContext(), R.color.text_subtle))
                        }
                        binding.tvQuickScreenShareStatus.setTextColor(
                            if (sharing && hasFrame) Color.parseColor("#34D399")
                            else inactiveSubtitleColor
                        )
                    }
                }

                launch {
                    KnowledgeGraphManager.snapshot.collect { snap ->
                        if (!isHidden && isAdded && _binding != null) {
                            binding.tvKnowledgeLayerCount.text = snap.totalLayerCount.toString()
                            orbHelper?.updateKnowledgeGraph(snap)
                        }
                    }
                }

                launch {
                    KnowledgeGraphManager.interruptionEvents.collect {
                        if (!isHidden && isAdded && _binding != null) {
                            orbHelper?.triggerInterruption()
                        }
                    }
                }

                launch {
                    combine(
                        viewModel.isSessionOn,
                        viewModel.isMicMuted,
                        viewModel.conversationState,
                        com.jarvis.assistant.background.JarvisConversationService.isStandby,
                        SessionStateManager.livingOrbState,
                        SessionStateManager.orbStatusDetail
                    ) { values ->
                        val isOn = values[0] as Boolean
                        val isMuted = values[1] as Boolean
                        val convState = values[2] as ConversationState
                        val isStandby = values[3] as Boolean
                        val livingState = values[4] as LivingOrbState
                        val detail = values[5] as String
                        HomeStatusState(isOn, isMuted, convState, isStandby, livingState, detail)
                    }.collect { status ->
                        if (isHidden || !isAdded || _binding == null) return@collect
                        binding.tvHoldHint.visibility = View.VISIBLE
                        when {
                            status.livingState == LivingOrbState.ERROR -> {
                                orbHelper?.updateLivingState(LivingOrbState.ERROR)
                                binding.tvListeningStatus.text = status.statusDetail.ifBlank { "CONNECTION ERROR" }.uppercase(java.util.Locale.ROOT)
                                binding.tvListeningStatus.setTextColor(Color.parseColor("#EF4444"))
                                binding.tvHoldHint.text = "Tap orb to reconnect"
                                binding.dotStatusGlow.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#EF4444"))
                            }
                            !status.isOn -> {
                                orbHelper?.updateLivingState(LivingOrbState.IDLE)
                                val hasApiKey = com.jarvis.assistant.data.preferences.GeminiApiKeyManager
                                    .getPool(preferences)
                                    .getActiveKey()
                                    .trim()
                                    .ifBlank { preferences.apiKey.trim() }
                                    .isNotBlank()
                                val appCtx = context?.applicationContext
                                val offlineStatus = if (appCtx != null) {
                                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                        com.jarvis.assistant.offline.OfflineBrainRouter.refreshStatus(appCtx)
                                    }
                                } else {
                                    null
                                }
                                if (_binding == null) return@collect
                                if (!hasApiKey && offlineStatus?.hasInstalledLlm != true) {
                                    binding.tvListeningStatus.text = "API KEY NEEDED • TAP MIC TO SETUP"
                                    binding.tvListeningStatus.setTextColor(Color.parseColor("#38BDF8"))
                                    binding.tvHoldHint.text = "Tap mic or orb to add your Gemini API key"
                                    binding.dotStatusGlow.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#38BDF8"))
                                } else if (!hasApiKey && offlineStatus?.hasInstalledLlm == true) {
                                    binding.tvListeningStatus.text = "অফলাইন ব্রেন প্রস্তুত • শুরু করতে ট্যাপ করুন"
                                    binding.tvListeningStatus.setTextColor(Color.parseColor("#06B6D4"))
                                    binding.tvHoldHint.text = "${offlineStatus?.activeLlmTitle.orEmpty()} • মাইক বা অর্ব-এ ট্যাপ করুন"
                                    binding.dotStatusGlow.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#06B6D4"))
                                } else {
                                    val isObsidian = preferences.appTheme == "dark"
                                    val idleTextColor = if (isObsidian) Color.WHITE else resolveAttrColor(R.attr.themeTextPrimary, Color.WHITE)
                                    binding.tvListeningStatus.text = "JARVIS OFF • TAP TO START"
                                    binding.tvListeningStatus.setTextColor(idleTextColor)
                                    binding.tvHoldHint.text = "Tap mic or orb to power on"
                                    binding.dotStatusGlow.backgroundTintList = ColorStateList.valueOf(
                                        if (isObsidian) Color.parseColor("#38BDF8") else Color.parseColor("#64748B")
                                    )
                                }
                                refreshSetupHubBadge()
                            }
                            status.isMuted || status.livingState == LivingOrbState.PAUSED -> {
                                orbHelper?.updateLivingState(LivingOrbState.PAUSED)
                                binding.tvListeningStatus.text = "MIC MUTED (PAUSED) • TAP TO TALK"
                                binding.tvListeningStatus.setTextColor(Color.parseColor("#EF4444"))
                                binding.tvHoldHint.text = "Microphone is muted • Tap mic to unmute"
                                binding.dotStatusGlow.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#EF4444"))
                            }
                            status.isStandby -> {
                                orbHelper?.updateLivingState(LivingOrbState.IDLE)
                                binding.tvListeningStatus.text = "STANDBY • SAY 'HEY JARVIS'"
                                binding.tvListeningStatus.setTextColor(Color.parseColor("#3B82F6"))
                                binding.tvHoldHint.text = "Listening for wake word • Hold mic to power off"
                                binding.dotStatusGlow.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#3B82F6"))
                            }
                            status.livingState == LivingOrbState.INTERRUPTED -> {
                                orbHelper?.updateLivingState(LivingOrbState.INTERRUPTED)
                                binding.tvListeningStatus.text = "INTERRUPTED • READY FOR YOU"
                                binding.tvListeningStatus.setTextColor(Color.parseColor("#EC4899"))
                                binding.tvHoldHint.text = "Listening to your new request…"
                                binding.dotStatusGlow.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#EC4899"))
                            }
                            status.livingState == LivingOrbState.SEARCHING -> {
                                orbHelper?.updateLivingState(LivingOrbState.SEARCHING)
                                binding.tvListeningStatus.text = "SEARCHING WEB & CONTEXT..."
                                binding.tvListeningStatus.setTextColor(Color.parseColor("#0EA5E9"))
                                binding.tvHoldHint.text = status.statusDetail.ifBlank { "Pulling live knowledge layers..." }
                                binding.dotStatusGlow.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#0EA5E9"))
                            }
                            status.livingState == LivingOrbState.SPEAKING || status.state == ConversationState.SPEAKING -> {
                                orbHelper?.updateLivingState(LivingOrbState.SPEAKING)
                                binding.tvListeningStatus.text = "JARVIS SPEAKING..."
                                binding.tvListeningStatus.setTextColor(Color.parseColor("#06B6D4"))
                                binding.tvHoldHint.text = "Speak anytime to interrupt"
                                binding.dotStatusGlow.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#06B6D4"))
                            }
                            status.state == ConversationState.ACKNOWLEDGING -> {
                                orbHelper?.updateLivingState(LivingOrbState.PROCESSING)
                                binding.tvListeningStatus.text = "GOT IT • ACKNOWLEDGING..."
                                binding.tvListeningStatus.setTextColor(Color.parseColor("#06B6D4"))
                                binding.tvHoldHint.text = status.statusDetail.ifBlank { "Executing right away..." }
                                binding.dotStatusGlow.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#06B6D4"))
                            }
                            status.livingState == LivingOrbState.PROCESSING || status.state == ConversationState.THINKING -> {
                                orbHelper?.updateLivingState(LivingOrbState.PROCESSING)
                                binding.tvListeningStatus.text = "THINKING..."
                                binding.tvListeningStatus.setTextColor(Color.parseColor("#818CF8"))
                                binding.tvHoldHint.text = status.statusDetail.ifBlank { "Synthesizing reasoning & context..." }
                                binding.dotStatusGlow.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#818CF8"))
                            }
                            status.livingState == LivingOrbState.LISTENING || status.state == ConversationState.LISTENING -> {
                                orbHelper?.updateLivingState(LivingOrbState.LISTENING)
                                binding.tvListeningStatus.text = "MIC ON • LISTENING..."
                                binding.tvListeningStatus.setTextColor(Color.parseColor("#10B981"))
                                binding.tvHoldHint.text = "Speak now • Tap to mute • Hold to power off"
                                binding.dotStatusGlow.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#10B981"))
                            }
                            else -> {
                                orbHelper?.updateLivingState(LivingOrbState.IDLE)
                                binding.tvListeningStatus.text = "MIC ON • READY"
                                binding.tvListeningStatus.setTextColor(Color.parseColor("#10B981"))
                                binding.tvHoldHint.text = "Tap to mute • Hold to power off"
                                binding.dotStatusGlow.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#10B981"))
                            }
                        }
                    }
                }

                launch {
                    viewModel.audioFrequency.collect { freq ->
                        if (isHidden || !isAdded || _binding == null) return@collect
                        val amp = freq.amplitude
                        val bass = freq.bass
                        val high = freq.high
                        pushExternalAudio(amp, bass, high)
                    }
                }

                launch {
                    viewModel.liveError.collect { error ->
                        if (isHidden || !isAdded || _binding == null) return@collect
                        if (error == null) {
                            hideLiveErrorOverlay()
                        } else {
                            showLiveErrorOverlay()
                            binding.tvLiveErrorTitle.text = error.title
                            binding.tvLiveErrorMessage.text = error.message
                            binding.btnFixLiveError.text = error.actionText

                            when (error.errorCode) {
                                "API_KEY_INVALID", "API_KEY_MISSING" -> {
                                    binding.ivLiveErrorIcon.setImageResource(R.drawable.ic_warning)
                                    binding.ivLiveErrorIcon.imageTintList = ColorStateList.valueOf(Color.parseColor("#EF4444"))
                                    binding.tvLiveErrorTitle.setTextColor(Color.parseColor("#EF4444"))
                                    binding.btnFixLiveError.setOnClickListener {
                                        startActivity(Intent(requireContext(), com.jarvis.assistant.ui.settings.ApiConnectionActivity::class.java))
                                    }
                                }
                                "ACCESSIBILITY_DISABLED" -> {
                                    binding.ivLiveErrorIcon.setImageResource(R.drawable.ic_settings_shield)
                                    binding.ivLiveErrorIcon.imageTintList = ColorStateList.valueOf(Color.parseColor("#F59E0B"))
                                    binding.tvLiveErrorTitle.setTextColor(Color.parseColor("#F59E0B"))
                                    binding.btnFixLiveError.setOnClickListener {
                                        PermissionHelper.openAccessibilitySettings(requireContext())
                                    }
                                }
                                "PERMISSIONS_MISSING" -> {
                                    binding.ivLiveErrorIcon.setImageResource(R.drawable.ic_settings_shield)
                                    binding.ivLiveErrorIcon.imageTintList = ColorStateList.valueOf(Color.parseColor("#F59E0B"))
                                    binding.tvLiveErrorTitle.setTextColor(Color.parseColor("#F59E0B"))
                                    binding.btnFixLiveError.setOnClickListener {
                                        startActivity(Intent(requireContext(), com.jarvis.assistant.ui.permission.PermissionActivity::class.java))
                                    }
                                }
                                else -> {
                                    binding.ivLiveErrorIcon.setImageResource(R.drawable.ic_warning)
                                    binding.ivLiveErrorIcon.imageTintList = ColorStateList.valueOf(Color.parseColor("#EF4444"))
                                    binding.tvLiveErrorTitle.setTextColor(Color.parseColor("#EF4444"))
                                    binding.btnFixLiveError.setOnClickListener {
                                        (activity as? MainActivity)?.handleMicOrOrbClick()
                                    }
                                }
                            }
                        }
                    }
                }

                launch {
                    viewModel.connectionStatus.collect { status ->
                        if (isHidden || !isAdded || _binding == null) return@collect
                        if (status.startsWith("ERROR")) {
                            binding.tvListeningStatus.text = status
                            binding.dotStatusGlow.backgroundTintList = ColorStateList.valueOf(
                                Color.parseColor("#EF4444")
                            )
                        }
                    }
                }
            }
        }
    }

    private fun showLiveErrorOverlay() {
        if (_binding == null) return
        val card = binding.cardLiveError
        if (card.visibility == View.VISIBLE && card.alpha == 1f) return
        card.alpha = 0f
        card.scaleX = 0.85f
        card.scaleY = 0.85f
        card.visibility = View.VISIBLE
        card.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(240)
            .setInterpolator(android.view.animation.OvershootInterpolator(1.15f))
            .start()
    }

    private fun hideLiveErrorOverlay(onEnd: (() -> Unit)? = null) {
        if (_binding == null) {
            onEnd?.invoke()
            return
        }
        val card = binding.cardLiveError
        if (card.visibility != View.VISIBLE) {
            onEnd?.invoke()
            return
        }
        card.animate()
            .alpha(0f)
            .scaleX(0.85f)
            .scaleY(0.85f)
            .setDuration(180)
            .withEndAction {
                if (_binding != null) {
                    card.visibility = View.GONE
                }
                onEnd?.invoke()
            }
            .start()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroyView() {
        homeScrollHandler.removeCallbacks(homeScrollSettleRunnable)
        isHomeScrolling = false
        greetingMotionAnimator?.cancel()
        greetingMotionAnimator = null
        homeVoiceAnnouncer.release()
        orbHelper?.destroy()
        orbHelper = null
        super.onDestroyView()
        _binding = null
    }
}

private data class HomeStatusState(
    val isOn: Boolean,
    val isMuted: Boolean,
    val state: ConversationState,
    val isStandby: Boolean,
    val livingState: LivingOrbState,
    val statusDetail: String
)
