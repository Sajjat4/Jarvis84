package com.jarvis.assistant.ui.home

import android.Manifest
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.jarvis.assistant.R
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.data.model.ConversationState
import com.jarvis.assistant.databinding.ActivityMainBinding
import com.jarvis.assistant.ui.chat.ChatFragment
import com.jarvis.assistant.ui.settings.SettingsFragment
import com.jarvis.assistant.util.PermissionHelper
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    companion object {
        const val TAB_HOME = 0
        const val TAB_CHAT = 1
        const val TAB_SETTINGS = 2
        const val TAB_UPDATES = 3
        const val EXTRA_START_SESSION_IF_DEAD = "extra_start_session_if_dead"
        const val EXTRA_WAKE_LOCKSCREEN_LAUNCH = "extra_wake_lockscreen_launch"
        const val EXTRA_WAKE_SESSION_ID = "extra_wake_session_id"
        const val EXTRA_WAKE_PHRASE = "extra_wake_phrase"
    }

    private lateinit var binding: ActivityMainBinding
    val viewModel: MainViewModel by viewModels()
    private var activeSnackbar: Snackbar? = null
    private val activityCreatedAtMs = System.currentTimeMillis()
    private var keySwitchBannerJob: kotlinx.coroutines.Job? = null
    private var autoStartJob: kotlinx.coroutines.Job? = null

    private var currentTab = TAB_HOME
    private var lastTabSwitchAt = 0L
    private var lastMicTapAt = 0L
    private var lastMicStateArgs: Triple<Boolean, Boolean, Boolean> = Triple(false, false, false)
    private var lastMicIconRes: Int = 0
    private var lastMicBgRes: Int = 0
    private var lastMicTintColor: Int? = null
    private var lastBottomDockBgRes: Int = 0
    private val homeFragment by lazy { HomeFragment() }
    private val chatFragment by lazy { ChatFragment() }
    private val settingsFragment by lazy { SettingsFragment() }
    private val updatesFragment by lazy { UpdatesFragment() }

    private var pendingAutoStartFromMic = false

    private val apiSetupLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val shouldAutoStart = pendingAutoStartFromMic
        pendingAutoStartFromMic = false
        val prefs = com.jarvis.assistant.JarvisApp.instance.preferences
        val activeKey = com.jarvis.assistant.data.preferences.GeminiApiKeyManager
            .getPool(prefs)
            .getActiveKey()
            .trim()
            .ifBlank { prefs.apiKey.trim() }
        if (homeFragment.isAdded) {
            homeFragment.refreshSetupHubBadge()
        }
        if ((result.resultCode == RESULT_OK || shouldAutoStart) && activeKey.isNotBlank()) {
            checkPermissionsAndStart()
        }
    }

    private val requestAudioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted: Boolean ->
        if (homeFragment.isAdded) {
            homeFragment.refreshSetupHubBadge()
        }
        if (isGranted) {
            checkPermissionsAndStart()
        } else {
            val permanentlyDenied = !androidx.core.app.ActivityCompat.shouldShowRequestPermissionRationale(
                this,
                Manifest.permission.RECORD_AUDIO
            )
            Snackbar.make(
                binding.rootMainLayout,
                if (permanentlyDenied) {
                    "Microphone permission is blocked. Enable it in Settings."
                } else {
                    "Microphone permission is required for voice conversation."
                },
                Snackbar.LENGTH_LONG
            ).setAction("PERMISSIONS") {
                if (permanentlyDenied) {
                    PermissionHelper.openAppSettings(this)
                } else {
                    startActivity(Intent(this, com.jarvis.assistant.ui.permission.PermissionActivity::class.java))
                }
            }.setAnchorView(binding.bottomDock).show()
        }
    }

    private val requestNotificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted: Boolean ->
        if (homeFragment.isAdded) {
            homeFragment.refreshSetupHubBadge()
        }
        if (isGranted) {
            checkPermissionsAndStart()
        } else {
            Snackbar.make(
                binding.rootMainLayout,
                "Notification permission is required to keep Jarvis active in background.",
                Snackbar.LENGTH_LONG
            ).setAction("PERMISSIONS") {
                startActivity(Intent(this, com.jarvis.assistant.ui.permission.PermissionActivity::class.java))
            }.setAnchorView(binding.bottomDock).show()
        }
    }

    private val mediaProjectionManager by lazy {
        getSystemService(MEDIA_PROJECTION_SERVICE) as android.media.projection.MediaProjectionManager
    }

    val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            try {
                val isReadyConn = JarvisConversationService.connectionStatus.value in setOf("LIVE", "OFFLINE")
                if (!JarvisConversationService.isSessionOn.value || !isReadyConn) {
                    Toast.makeText(this, "Start Jarvis and wait for LIVE before sharing your screen.", Toast.LENGTH_LONG).show()
                    return@registerForActivityResult
                }
                if (!JarvisConversationService.elevateToMediaProjection()) {
                    Toast.makeText(this, "Could not start Android's screen-capture service.", Toast.LENGTH_LONG).show()
                    return@registerForActivityResult
                }
                val projection = mediaProjectionManager.getMediaProjection(result.resultCode, result.data!!)
                if (projection == null) {
                    JarvisConversationService.demoteFromMediaProjection()
                    Toast.makeText(this, "Android did not start screen capture. Please try again.", Toast.LENGTH_LONG).show()
                    return@registerForActivityResult
                }
                val metrics = android.util.DisplayMetrics()
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay.getRealMetrics(metrics)
                val started = JarvisConversationService.startScreenCapture(projection, metrics)
                if (!started) {
                    JarvisConversationService.demoteFromMediaProjection()
                    Toast.makeText(this, "Android did not start screen capture. Please try again.", Toast.LENGTH_LONG).show()
                    return@registerForActivityResult
                }
                Toast.makeText(this, "Checking screen capture…", Toast.LENGTH_SHORT).show()
                lifecycleScope.launch {
                    delay(2500L)
                    val captureManager = com.jarvis.assistant.vision.ScreenCaptureManager.getInstance()
                    if (!captureManager.isSharing.value) return@launch
                    if (captureManager.hasReceivedFrame.value) {
                        Toast.makeText(this@MainActivity, "Screen sharing is live. Jarvis is receiving screen frames.", Toast.LENGTH_LONG).show()
                    } else {
                        JarvisConversationService.stopScreenCapture()
                        Toast.makeText(this@MainActivity, "No screen frames arrived, so sharing was stopped. Please try again.", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("MainActivity", "Error starting MediaProjection: ${e.message}", e)
                JarvisConversationService.demoteFromMediaProjection()
                Toast.makeText(this, "Screen capture failed: ${e.message}", Toast.LENGTH_LONG).show()
            }
        } else {
            Toast.makeText(this, "Screen capture permission denied.", Toast.LENGTH_SHORT).show()
        }
    }

    private var appliedThemeKey: String = ""
    private var appliedCustomHex: String = ""

    fun toggleScreenShare() {
        if (com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().isSharing.value) {
            JarvisConversationService.stopScreenCapture()
            Toast.makeText(this, "Screen sharing stopped.", Toast.LENGTH_SHORT).show()
        } else {
            val isReadyConn = JarvisConversationService.connectionStatus.value in setOf("LIVE", "OFFLINE")
            if (!JarvisConversationService.isSessionOn.value || !isReadyConn) {
                Toast.makeText(this, "Start Jarvis and wait for LIVE before sharing your screen.", Toast.LENGTH_LONG).show()
                return
            }
            screenCaptureLauncher.launch(
                com.jarvis.assistant.vision.ScreenCaptureManager.createFullScreenCaptureIntent(mediaProjectionManager)
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        com.jarvis.assistant.util.ThemeManager.applyTheme(this)
        val prefs = com.jarvis.assistant.JarvisApp.instance.preferences
        appliedThemeKey = prefs.appTheme
        appliedCustomHex = prefs.customThemeColor
        super.onCreate(savedInstanceState)
        applyLockscreenWakeFlagsIfNeeded(intent)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        if (!com.jarvis.assistant.security.AppIdentityVerifier.isTrustedRelease(this)) {
            MaterialAlertDialogBuilder(this)
                .setTitle("App integrity check failed")
                .setMessage("This JARVIS build is not signed with the configured official release certificate. Sensitive features have been blocked.")
                .setCancelable(false)
                .setPositiveButton("Close") { _, _ -> finish() }
                .show()
            return
        }

        com.jarvis.assistant.util.ThemeManager.applyDynamicBackground(binding.rootMainLayout)

        currentTab = savedInstanceState?.getInt("CURRENT_TAB", TAB_HOME) ?: TAB_HOME

        // Clear any old restored fragments to prevent ghost overlapping
        val existingFragments = supportFragmentManager.fragments
        if (existingFragments.isNotEmpty()) {
            val trans = supportFragmentManager.beginTransaction()
            for (fragment in existingFragments) {
                trans.remove(fragment)
            }
            trans.commitNowAllowingStateLoss()
        }

        // Attach only the active tab initially; non-active tabs are inflated lazily when selected
        // to keep cold-start main-thread inflation light and stall-free.
        val initialFrag = fragmentForTab(currentTab)
        supportFragmentManager.beginTransaction()
            .add(R.id.fragmentContainer, initialFrag, tagForTab(currentTab))
            .commitNow()

        setupNavigationDock()
        setupKeyboardAndSystemInsets()
        updateDockUI(currentTab, animate = false)
        observeViewModel()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (currentTab != TAB_HOME) {
                    selectTab(TAB_HOME)
                } else {
                    // Preserve Android's normal root behavior (return to launcher) only
                    // after the user is already on JARVIS Home.
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })

        // Only auto-start when explicitly launched via deep link / Assistant action; normal app open stays idle until user taps mic or says "Hey Jarvis"
        val fromDeepLink = isStartSessionDeepLink(intent)
        if (fromDeepLink) {
            viewModel.hungUpInCurrentForeground = false
            autoStartSessionIfDead(force = true)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyLockscreenWakeFlagsIfNeeded(intent)
        if (isStartSessionDeepLink(intent)) {
            viewModel.hungUpInCurrentForeground = false
            selectTab(TAB_HOME)
            autoStartSessionIfDead(force = true)
        }
    }

    private fun applyLockscreenWakeFlagsIfNeeded(intent: Intent?) {
        val sessionId = intent?.getStringExtra(EXTRA_WAKE_SESSION_ID)
        val lockLaunch = intent?.getBooleanExtra(EXTRA_WAKE_LOCKSCREEN_LAUNCH, false) == true
        if (!sessionId.isNullOrBlank()) {
            com.jarvis.assistant.wake.WakeWordDiagnostics.markLatencyT2UiVisible(sessionId)
            com.jarvis.assistant.wake.WakeWordNotifications.cancelFullScreenWakeNotification(this)
        }
        if (lockLaunch) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                setShowWhenLocked(true)
                setTurnScreenOn(true)
            } else {
                @Suppress("DEPRECATION")
                window.addFlags(
                    android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                        android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                )
            }
        }
    }

    private fun isStartSessionDeepLink(intent: Intent?): Boolean {
        if (intent == null) return false
        if (intent.action == Intent.ACTION_ASSIST || intent.action == Intent.ACTION_VOICE_COMMAND) {
            return true
        }
        if (intent.getBooleanExtra(EXTRA_START_SESSION_IF_DEAD, false)) return true
        val data = intent.data ?: return false
        return data.scheme == "jarvis" && data.host == "session"
    }

    private fun autoStartSessionIfDead(force: Boolean = false) {
        if (autoStartJob?.isActive == true && !force) return
        autoStartJob?.cancel()
        autoStartJob = lifecycleScope.launch {
            val prefs = com.jarvis.assistant.JarvisApp.instance.preferences
            prefs.awaitSecurePrefsReady()
            if (!JarvisConversationService.isSessionOn.value && (force || !viewModel.hungUpInCurrentForeground)) {
                val hasAudio = PermissionHelper.hasRecordAudioPermission(this@MainActivity)
                val hasNotif = PermissionHelper.hasNotificationPermission(this@MainActivity)
                val apiKey = com.jarvis.assistant.data.preferences.GeminiApiKeyManager
                    .getPool(prefs)
                    .getActiveKey()
                    .trim()
                    .ifBlank { prefs.apiKey.trim() }
                val hasOfflineLlm = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.jarvis.assistant.offline.OfflineBrainRouter.refreshStatus(applicationContext).hasInstalledLlm
                }
                if (hasAudio && hasNotif && (apiKey.isNotBlank() || hasOfflineLlm)) {
                    viewModel.hungUpInCurrentForeground = false
                    checkPermissionsAndStart()
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("CURRENT_TAB", currentTab)
    }

    override fun onStart() {
        super.onStart()
        // When entering app, hide the background system edge lighting so in-app UI stays clean
        JarvisConversationService.getSystemEdgeLightingOverlay()?.hide()
        val appCtx = applicationContext
        com.jarvis.assistant.JarvisApp.instance.appScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            if (!JarvisConversationService.isSessionOn.value &&
                PermissionHelper.hasRecordAudioPermission(appCtx) &&
                com.jarvis.assistant.wake.WakeWordRuntimeController.isBackgroundMonitoringEnabled(appCtx)
            ) {
                com.jarvis.assistant.wake.WakeWordRuntimeController.ensureBackgroundWakeWordRunning(
                    appCtx,
                    reason = "main_activity_start"
                )
            }
        }
        // Keep standby idle until explicit user tap or strict "Hey Jarvis" wake word detection
    }

    override fun onResume() {
        super.onResume()
        JarvisConversationService.getSystemEdgeLightingOverlay()?.hide()
        viewModel.refreshSettings()
        refreshHomeSetupBadge()
        if (com.jarvis.assistant.util.PermissionHelper.isAccessibilityServiceEnabled(this)) {
            val err = JarvisConversationService.liveError.value
            if (err?.errorCode == "ACCESSIBILITY_DISABLED") {
                JarvisConversationService.clearLiveError()
            }
        }
        val prefs = com.jarvis.assistant.JarvisApp.instance.preferences
        if (appliedThemeKey != prefs.appTheme || appliedCustomHex != prefs.customThemeColor) {
            appliedThemeKey = prefs.appTheme
            appliedCustomHex = prefs.customThemeColor
            recreate()
        } else if (prefs.appTheme == "dark") {
            com.jarvis.assistant.util.ThemeManager.applyHomeObsidianSystemBars(this)
        } else {
            com.jarvis.assistant.util.ThemeManager.applyThemeSystemBars(this)
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        val hasActiveTask = com.jarvis.assistant.automation.agent.AgentTaskEngine.current() != null
        // When leaving app, activate edge lighting only if a live session or active task is running
        if (JarvisConversationService.isSessionOn.value || hasActiveTask) {
            JarvisConversationService.getSystemEdgeLightingOverlay()?.show()
        } else {
            JarvisConversationService.getSystemEdgeLightingOverlay()?.hide()
        }
    }

    override fun onStop() {
        super.onStop()
        viewModel.hungUpInCurrentForeground = false
        val hasActiveTask = com.jarvis.assistant.automation.agent.AgentTaskEngine.current() != null
        if (JarvisConversationService.isSessionOn.value || hasActiveTask) {
            JarvisConversationService.getSystemEdgeLightingOverlay()?.show()
        } else {
            JarvisConversationService.getSystemEdgeLightingOverlay()?.hide()
            val appCtx = applicationContext
            com.jarvis.assistant.JarvisApp.instance.appScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                if (PermissionHelper.hasRecordAudioPermission(appCtx) &&
                    com.jarvis.assistant.wake.WakeWordRuntimeController.isBackgroundMonitoringEnabled(appCtx)
                ) {
                    com.jarvis.assistant.wake.WakeWordRuntimeController.ensureBackgroundWakeWordRunning(
                        appCtx,
                        reason = "app_backgrounded"
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        if (!isChangingConfigurations && !JarvisConversationService.isSessionOn.value) {
            val appCtx = applicationContext
            com.jarvis.assistant.JarvisApp.instance.appScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                if (PermissionHelper.hasRecordAudioPermission(appCtx) &&
                    com.jarvis.assistant.wake.WakeWordRuntimeController.isBackgroundMonitoringEnabled(appCtx)
                ) {
                    com.jarvis.assistant.wake.WakeWordRuntimeController.ensureBackgroundWakeWordRunning(
                        appCtx,
                        reason = "main_activity_destroyed"
                    )
                }
            }
        }
        super.onDestroy()
    }

    private fun setupNavigationDock() {
        binding.tabHome.setOnClickListener { selectTab(TAB_HOME) }
        binding.tabChat.setOnClickListener { selectTab(TAB_CHAT) }
        binding.tabSettings.setOnClickListener { selectTab(TAB_SETTINGS) }
        binding.tabUpdates.setOnClickListener { selectTab(TAB_UPDATES) }

        com.jarvis.assistant.ui.widget.ButterflyButtonEffect.attach(
            binding.pillTabMic,
            style = com.jarvis.assistant.ui.widget.ButterflyButtonEffect.Style.HERO_CTA,
            cornerRadiusDp = 28f
        )

        binding.tabMic.setOnClickListener {
            handleMicOrOrbClick()
        }

        binding.tabMic.setOnLongClickListener {
            handleHoldMicOrOrb()
            true
        }
    }

    private fun setupKeyboardAndSystemInsets() {
        val baseDockBottomMargin =
            (binding.bottomDock.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.bottomMargin
                ?: (10 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootMainLayout) { _, insets ->
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val sysBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )

            val dockLp = binding.bottomDock.layoutParams as? android.view.ViewGroup.MarginLayoutParams
            if (dockLp != null) {
                val targetBottomMargin = baseDockBottomMargin + sysBars.bottom
                if (dockLp.bottomMargin != targetBottomMargin) {
                    dockLp.bottomMargin = targetBottomMargin
                    binding.bottomDock.layoutParams = dockLp
                }
            }

            val topPad = if (currentTab == TAB_HOME) 0 else sysBars.top
            val targetDockVis = if (imeVisible) View.GONE else View.VISIBLE
            if (binding.bottomDock.visibility != targetDockVis) {
                binding.bottomDock.visibility = targetDockVis
            }
            if (binding.dockCurvedLine.visibility != targetDockVis) {
                binding.dockCurvedLine.visibility = targetDockVis
            }
            val targetBottomPad = if (imeVisible) imeBottom else 0
            val fc = binding.fragmentContainer
            if (fc.paddingLeft != sysBars.left ||
                fc.paddingTop != topPad ||
                fc.paddingRight != sysBars.right ||
                fc.paddingBottom != targetBottomPad
            ) {
                fc.setPadding(sysBars.left, topPad, sysBars.right, targetBottomPad)
            }
            insets
        }
    }

    fun selectTab(tab: Int) {
        if (tab == currentTab) return
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastTabSwitchAt < 180L) return
        lastTabSwitchAt = now

        val previousTab = currentTab
        currentTab = tab

        val tabs = listOf(
            TAB_HOME to homeFragment,
            TAB_CHAT to chatFragment,
            TAB_SETTINGS to settingsFragment,
            TAB_UPDATES to updatesFragment
        )

        val trans = supportFragmentManager.beginTransaction()
        val targetFrag = fragmentForTab(tab)
        if (!targetFrag.isAdded) {
            trans.add(R.id.fragmentContainer, targetFrag, tagForTab(tab))
        }
        tabs.forEach { (tabId, frag) ->
            if (tabId == tab) {
                trans.show(frag)
            } else if (frag.isAdded) {
                trans.hide(frag)
            }
        }
        trans.commitNowAllowingStateLoss()

        tabs.forEach { (tabId, frag) ->
            val v = frag.view
            if (v != null) {
                if (tabId == tab) {
                    v.visibility = View.VISIBLE
                    if (tabId != TAB_HOME) {
                        com.jarvis.assistant.util.ThemeManager.applyDynamicBackground(v)
                    }
                    if (previousTab != tab) {
                        v.alpha = 0f
                        v.translationX = if (tab > previousTab) 18f else -18f
                        v.animate().cancel()
                        v.animate()
                            .alpha(1f)
                            .translationX(0f)
                            .setDuration(190L)
                            .setInterpolator(android.view.animation.DecelerateInterpolator())
                            .start()
                    } else {
                        v.alpha = 1f
                        v.translationX = 0f
                    }
                } else {
                    v.animate().cancel()
                    v.visibility = View.GONE
                }
            }
        }

        updateDockUI(tab, animate = true)
        if ((previousTab == TAB_HOME) != (tab == TAB_HOME)) {
            ViewCompat.requestApplyInsets(binding.rootMainLayout)
        }
    }

    private fun fragmentForTab(tab: Int): Fragment = when (tab) {
        TAB_CHAT -> chatFragment
        TAB_SETTINGS -> settingsFragment
        TAB_UPDATES -> updatesFragment
        else -> homeFragment
    }

    private fun tagForTab(tab: Int): String = "TAB_$tab"

    private fun isObsidianBlackTheme(): Boolean {
        return try {
            com.jarvis.assistant.JarvisApp.instance.preferences.appTheme == "dark"
        } catch (_: Exception) {
            true
        }
    }

    private fun updateDockUI(tab: Int, animate: Boolean = true) {
        val isObsidian = isObsidianBlackTheme()
        if (isObsidian) {
            com.jarvis.assistant.util.ThemeManager.applyHomeObsidianSystemBars(this)
            if (lastBottomDockBgRes != R.drawable.bg_home_dock) {
                lastBottomDockBgRes = R.drawable.bg_home_dock
                binding.bottomDock.setBackgroundResource(R.drawable.bg_home_dock)
            }
            binding.dockCurvedLine.setAccentColorOverride(android.graphics.Color.parseColor("#38BDF8"))
        } else {
            com.jarvis.assistant.util.ThemeManager.applyThemeSystemBars(this)
            if (lastBottomDockBgRes != R.drawable.bg_jarvis_dock) {
                lastBottomDockBgRes = R.drawable.bg_jarvis_dock
                binding.bottomDock.setBackgroundResource(R.drawable.bg_jarvis_dock)
            }
            binding.dockCurvedLine.setAccentColorOverride(null)
        }

        val activeBgRes = if (isObsidian) R.drawable.bg_home_dock_item_active else R.drawable.bg_dock_item_active

        val inactiveColor: Int
        val activeTextColor: Int
        if (isObsidian) {
            activeTextColor = android.graphics.Color.WHITE
            inactiveColor = android.graphics.Color.parseColor("#8E8E93")
        } else {
            val tvMuted = android.util.TypedValue()
            theme.resolveAttribute(R.attr.themeTextMuted, tvMuted, true)
            inactiveColor = if (tvMuted.data != 0) tvMuted.data else ContextCompat.getColor(this, R.color.text_subtle)

            val tvPrimary = android.util.TypedValue()
            theme.resolveAttribute(R.attr.themeTextPrimary, tvPrimary, true)
            activeTextColor = if (tvPrimary.data != 0) tvPrimary.data else android.graphics.Color.WHITE
        }

        val navItems = listOf(
            Triple(TAB_HOME, binding.pillTabHome, Pair(binding.ivTabHome, binding.tvTabHome)),
            Triple(TAB_CHAT, binding.pillTabChat, Pair(binding.ivTabChat, binding.tvTabChat)),
            Triple(TAB_SETTINGS, binding.pillTabSettings, Pair(binding.ivTabSettings, binding.tvTabSettings)),
            Triple(TAB_UPDATES, binding.pillTabUpdates, Pair(binding.ivTabUpdates, binding.tvTabUpdates))
        )

        navItems.forEach { (tabId, pill, views) ->
            val isSelected = tabId == tab
            val (iv, tv) = views
            if (isSelected) {
                pill.setBackgroundResource(activeBgRes)
                pill.animate().cancel()
                if (animate) {
                    pill.alpha = 0f
                    pill.scaleX = 0.88f
                    pill.scaleY = 0.88f
                    pill.animate()
                        .alpha(1f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(240)
                        .setInterpolator(android.view.animation.OvershootInterpolator(1.2f))
                        .start()
                } else {
                    pill.alpha = 1f
                    pill.scaleX = 1f
                    pill.scaleY = 1f
                }
                iv.imageTintList = ColorStateList.valueOf(activeTextColor)
                tv.setTextColor(activeTextColor)
                tv.alpha = 1f
            } else {
                pill.animate().cancel()
                pill.setBackgroundResource(0)
                pill.alpha = 1f
                pill.scaleX = 1f
                pill.scaleY = 1f
                iv.imageTintList = ColorStateList.valueOf(inactiveColor)
                tv.setTextColor(inactiveColor)
                tv.alpha = 0.85f
            }
        }

        applyMicDockAppearance(
            isOn = lastMicStateArgs.first,
            isMuted = lastMicStateArgs.second,
            isActiveWave = lastMicStateArgs.third
        )
    }

    private fun applyMicDockAppearance(isOn: Boolean, isMuted: Boolean, isActiveWave: Boolean) {
        val isObsidian = isObsidianBlackTheme()
        val targetIconRes = when {
            !isOn -> R.drawable.ic_mic_jarvis
            isMuted -> R.drawable.ic_mic_mute_jarvis
            else -> R.drawable.ic_mic_jarvis
        }
        val targetTint = when {
            !isOn -> if (isObsidian) android.graphics.Color.parseColor("#E5E5EA") else android.graphics.Color.parseColor("#94A3B8")
            else -> android.graphics.Color.WHITE
        }
        val targetBgRes = when {
            !isOn -> if (isObsidian) R.drawable.bg_home_dock_mic_off else R.drawable.bg_dock_mic_off
            isMuted -> R.drawable.bg_dock_mic_muted
            else -> if (isObsidian) R.drawable.bg_home_dock_mic_amber else R.drawable.bg_dock_mic_highlight
        }

        if (lastMicIconRes != targetIconRes) {
            lastMicIconRes = targetIconRes
            binding.ivTabMic.setImageResource(targetIconRes)
        }
        if (lastMicTintColor != targetTint) {
            lastMicTintColor = targetTint
            binding.ivTabMic.imageTintList = ColorStateList.valueOf(targetTint)
            binding.tvTabMic.setTextColor(targetTint)
        }
        if (lastMicBgRes != targetBgRes) {
            lastMicBgRes = targetBgRes
            binding.pillTabMic.setBackgroundResource(targetBgRes)
        }

        if (!isOn) {
            binding.pillTabMic.animate().cancel()
            binding.pillTabMic.alpha = if (isObsidian) 1f else 0.85f
            binding.pillTabMic.scaleX = 1f
            binding.pillTabMic.scaleY = 1f
        } else if (isMuted) {
            binding.pillTabMic.animate().cancel()
            binding.pillTabMic.alpha = 1f
            binding.pillTabMic.scaleX = 1f
            binding.pillTabMic.scaleY = 1f
        } else {
            binding.pillTabMic.alpha = 1f
            if (isActiveWave) {
                binding.pillTabMic.animate()
                    .scaleX(1.08f)
                    .scaleY(1.08f)
                    .setDuration(300)
                    .start()
            } else {
                binding.pillTabMic.animate().cancel()
                binding.pillTabMic.scaleX = 1f
                binding.pillTabMic.scaleY = 1f
            }
        }
    }

    fun handleMicOrOrbClick() {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastMicTapAt < 250L) return
        lastMicTapAt = now

        if (!JarvisConversationService.isSessionOn.value) {
            ensureApiKeyAndStartVoiceSession()
        } else if (JarvisConversationService.conversationState.value == ConversationState.SPEAKING) {
            JarvisConversationService.interruptPlayback()
        } else {
            viewModel.toggleMicMute()
        }
    }

    fun handleHoldMicOrOrb() {
        binding.tabMic.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        if (JarvisConversationService.isSessionOn.value) {
            viewModel.turnOffSession()
        } else {
            ensureApiKeyAndStartVoiceSession()
        }
    }

    private fun ensureApiKeyAndStartVoiceSession() {
        lifecycleScope.launch {
            val prefs = com.jarvis.assistant.JarvisApp.instance.preferences
            prefs.awaitSecurePrefsReady()
            val activeKey = com.jarvis.assistant.data.preferences.GeminiApiKeyManager
                .getPool(prefs)
                .getActiveKey()
                .trim()
                .ifBlank { prefs.apiKey.trim() }
            val errCode = JarvisConversationService.liveError.value?.errorCode
            val hasOfflineLlm = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.jarvis.assistant.offline.OfflineBrainRouter.refreshStatus(applicationContext).hasInstalledLlm
            }
            val needsApiKey = !hasOfflineLlm && (activeKey.isBlank() ||
                errCode == "API_KEY_MISSING" ||
                errCode == "API_KEY_INVALID")

            if (needsApiKey) {
                openSetupCenterSheet(triggeredFromMic = true)
            } else {
                checkPermissionsAndStart()
            }
        }
    }

    fun openSetupCenterSheet(triggeredFromMic: Boolean) {
        if (isFinishing || isDestroyed) return
        val existing = supportFragmentManager.findFragmentByTag(
            com.jarvis.assistant.ui.setup.SetupCenterBottomSheet.TAG
        )
        if (existing != null) return
        if (!supportFragmentManager.isStateSaved) {
            com.jarvis.assistant.ui.setup.SetupCenterBottomSheet
                .newInstance(triggeredFromMic = triggeredFromMic)
                .show(
                    supportFragmentManager,
                    com.jarvis.assistant.ui.setup.SetupCenterBottomSheet.TAG
                )
        } else {
            openApiSettingsForMicSetup(triggeredFromMic)
        }
    }

    fun openStatusSheet() {
        if (isFinishing || isDestroyed) return
        val existing = supportFragmentManager.findFragmentByTag(
            com.jarvis.assistant.ui.status.StatusSheetDialogFragment.TAG
        )
        if (existing != null) return
        if (!supportFragmentManager.isStateSaved) {
            com.jarvis.assistant.ui.status.StatusSheetDialogFragment()
                .show(
                    supportFragmentManager,
                    com.jarvis.assistant.ui.status.StatusSheetDialogFragment.TAG
                )
        }
    }

    fun openApiSettingsForMicSetup(triggeredFromMic: Boolean) {
        pendingAutoStartFromMic = triggeredFromMic
        val intent = Intent(this, com.jarvis.assistant.ui.settings.ApiConnectionActivity::class.java)
            .putExtra(com.jarvis.assistant.ui.settings.ApiConnectionActivity.EXTRA_LAUNCHED_FROM_MIC, triggeredFromMic)
        apiSetupLauncher.launch(intent)
    }

    fun startVoiceSessionAfterSetup() {
        refreshHomeSetupBadge()
        checkPermissionsAndStart()
    }

    fun refreshHomeSetupBadge() {
        if (homeFragment.isAdded) {
            homeFragment.refreshSetupHubBadge()
        }
    }

    fun handleTurnOff() {
        handleHoldMicOrOrb()
    }

    fun handlePowerClick() {
        handleHoldMicOrOrb()
    }

    private var hasShownBatteryNotice = false

    private fun checkPermissionsAndStart() {
        if (!PermissionHelper.hasRecordAudioPermission(this)) {
            requestAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }

        if (!PermissionHelper.hasNotificationPermission(this)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }

        lifecycleScope.launch {
            val prefs = com.jarvis.assistant.JarvisApp.instance.preferences
            prefs.awaitSecurePrefsReady()
            val activeKey = com.jarvis.assistant.data.preferences.GeminiApiKeyManager
                .getPool(prefs)
                .getActiveKey()
                .trim()
                .ifBlank { prefs.apiKey.trim() }
            val hasOfflineLlm = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.jarvis.assistant.offline.OfflineBrainRouter.refreshStatus(applicationContext).hasInstalledLlm
            }
            if (activeKey.isBlank() && !hasOfflineLlm) {
                openSetupCenterSheet(triggeredFromMic = true)
                return@launch
            }

            viewModel.startSession()

            if (!PermissionHelper.hasBatteryOptimizationPermission(this@MainActivity) && !hasShownBatteryNotice) {
                hasShownBatteryNotice = true
                Snackbar.make(
                    binding.rootMainLayout,
                    "Allow unrestricted battery so wake-word works reliably in background.",
                    Snackbar.LENGTH_LONG
                ).setAction("ALLOW") {
                    PermissionHelper.requestBatteryOptimization(this@MainActivity)
                }.setAnchorView(binding.bottomDock).show()
            }
        }
    }

    private fun showBatteryPermissionDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Unrestricted Battery Required")
            .setMessage("Jarvis requires Unrestricted Battery access so it can stay active in the background and respond to wake words.\n\nPlease allow it or open Settings.")
            .setPositiveButton("ALLOW") { _, _ ->
                PermissionHelper.requestBatteryOptimization(this)
            }
            .setNeutralButton("OPEN SETTINGS") { _, _ ->
                selectTab(TAB_SETTINGS)
            }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    private fun observeViewModel() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    var lastDockSig: Triple<Boolean, Boolean, Boolean>? = null
                    combine(viewModel.isMicMuted, viewModel.conversationState, viewModel.isSessionOn) { isMuted, state, isOn ->
                        Triple(isMuted, state, isOn)
                    }.collect { (isMuted, state, isOn) ->
                        com.jarvis.assistant.ui.widget.ButterflyButtonEffect.setSessionIdlePaused(isOn)
                        val isActiveWave = state == ConversationState.LISTENING || state == ConversationState.SPEAKING
                        val dockSig = Triple(isOn, isMuted, isActiveWave)
                        if (dockSig == lastDockSig) return@collect
                        lastDockSig = dockSig
                        lastMicStateArgs = dockSig
                        applyMicDockAppearance(isOn, isMuted, isActiveWave)
                    }
                }

                launch {
                    viewModel.eventFlow.collect { message ->
                        activeSnackbar?.dismiss()
                        activeSnackbar = Snackbar.make(binding.rootMainLayout, message, Snackbar.LENGTH_SHORT).apply {
                            setAnchorView(binding.bottomDock)
                            show()
                        }
                    }
                }

                launch {
                    val prefs = com.jarvis.assistant.JarvisApp.instance.preferences
                    com.jarvis.assistant.data.preferences.GeminiApiKeyManager.getPool(prefs)
                        .switchEvents.collect { event ->
                            if (event.timestampMs >= activityCreatedAtMs - 1000L) {
                                showKeySwitchBanner(event, prefs.isReduceMotionEnabled)
                            }
                        }
                }

                launch {
                    com.jarvis.assistant.JarvisApp.instance.missingAppPrompts.collect { prompt ->
                        showMissingAppChoiceDialog(prompt)
                    }
                }
            }
        }
    }

    private fun showMissingAppChoiceDialog(
        prompt: com.jarvis.assistant.automation.intelligence.PendingNotInstalledPrompt
    ) {
        val jarvisApp = com.jarvis.assistant.JarvisApp.instance
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle("${prompt.appName} Not Installed")
            .setMessage(prompt.promptMessage)
            .setPositiveButton("Install from Play Store") { _, _ ->
                jarvisApp.conversationContextManager.setPendingNotInstalledPrompt(null)
                val msg = jarvisApp.directAppLauncher.handleMissingAppChoice(
                    prompt,
                    com.jarvis.assistant.automation.intelligence.MissingAppAction.OPEN_PLAY_STORE
                )
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel") { _, _ ->
                jarvisApp.conversationContextManager.setPendingNotInstalledPrompt(null)
                jarvisApp.directAppLauncher.handleMissingAppChoice(
                    prompt,
                    com.jarvis.assistant.automation.intelligence.MissingAppAction.CANCEL
                )
            }

        if (!prompt.verifiedWebsiteUrl.isNullOrBlank()) {
            builder.setNeutralButton("Open Website") { _, _ ->
                jarvisApp.conversationContextManager.setPendingNotInstalledPrompt(null)
                val msg = jarvisApp.directAppLauncher.handleMissingAppChoice(
                    prompt,
                    com.jarvis.assistant.automation.intelligence.MissingAppAction.OPEN_WEBSITE
                )
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }
        builder.show()
    }

    private fun showKeySwitchBanner(
        event: com.jarvis.assistant.data.preferences.GeminiKeySwitchEvent,
        reduceMotion: Boolean
    ) {
        val banner = binding.cardKeySwitchBanner
        val pulse = binding.viewKeySwitchPulse
        val reasonText = when (event.reason) {
            "QUOTA_EXHAUSTED" -> "${event.fromLabel ?: "Previous key"} hit limit"
            "API_KEY_INVALID" -> "${event.fromLabel ?: "Previous key"} rejected"
            "COOLDOWN_RECOVERED" -> "Primary key recovered"
            else -> "Manual switch"
        }
        binding.tvKeySwitchTitle.text = if (event.isRecoveryToEarlierKey && event.reason == "COOLDOWN_RECOVERED") {
            "API Key Restored • ${event.toLabel}"
        } else {
            "API Auto-Switched • ${event.toLabel}"
        }
        binding.tvKeySwitchSubtitle.text = "$reasonText → ${event.toLabel} (${event.toMaskedKey})"

        keySwitchBannerJob?.cancel()
        banner.animate().cancel()
        pulse.animate().cancel()
        banner.visibility = View.VISIBLE

        if (reduceMotion) {
            banner.alpha = 1f
            banner.translationY = 0f
            banner.scaleX = 1f
            banner.scaleY = 1f
        } else {
            banner.alpha = 0f
            banner.translationY = -42f
            banner.scaleX = 0.94f
            banner.scaleY = 0.94f
            banner.animate()
                .alpha(1f)
                .translationY(0f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(320L)
                .setInterpolator(android.view.animation.OvershootInterpolator(1.1f))
                .start()

            pulse.scaleX = 0.7f
            pulse.scaleY = 0.7f
            pulse.alpha = 0.85f
            pulse.animate()
                .scaleX(1.65f)
                .scaleY(1.65f)
                .alpha(0.15f)
                .setDuration(680L)
                .start()
        }

        keySwitchBannerJob = lifecycleScope.launch {
            delay(4000L)
            if (reduceMotion) {
                banner.visibility = View.GONE
            } else {
                banner.animate()
                    .alpha(0f)
                    .translationY(-32f)
                    .setDuration(240L)
                    .withEndAction { banner.visibility = View.GONE }
                    .start()
            }
        }
    }
}
