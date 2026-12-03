package com.jarvis.assistant.ui.settings

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewClientCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.snackbar.Snackbar
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.automation.session.AvatarState
import com.jarvis.assistant.data.preferences.AvatarSettings
import com.jarvis.assistant.data.preferences.AvatarSettingsDataStore
import com.jarvis.assistant.ui.agent.DynamicOverlayAvatarView
import com.jarvis.assistant.ui.grok.GrokBotSoundManager
import com.jarvis.assistant.util.ThemeManager
import kotlinx.coroutines.launch

class OverlayAvatarActivity : AppCompatActivity() {

    private val preferences get() = JarvisApp.instance.preferences
    private lateinit var dataStore: AvatarSettingsDataStore

    private lateinit var previewAvatarView: DynamicOverlayAvatarView
    private lateinit var spinnerPreviewState: Spinner

    private lateinit var seekBarAvatarSize: SeekBar
    private lateinit var tvAvatarSizePercent: TextView

    private lateinit var spinnerAvatarStyle: Spinner
    private lateinit var spinnerSoundProfile: Spinner
    private lateinit var spinnerAnimationSpeed: Spinner
    private lateinit var spinnerColorTheme: Spinner

    private lateinit var switchParticleAnimation: SwitchCompat
    private lateinit var switchAudioWaveform: SwitchCompat
    private lateinit var switchShowStatusText: SwitchCompat
    private lateinit var switchReduceMotion: SwitchCompat

    private lateinit var switchAudioFeedback: SwitchCompat
    private lateinit var switchHapticFeedback: SwitchCompat

    private lateinit var btnPreviewIdle: MaterialButton
    private lateinit var btnPreviewWorking: MaterialButton
    private lateinit var btnPreviewSpeaking: MaterialButton
    private lateinit var btnPreviewSuccess: MaterialButton

    private lateinit var switchOverlayEnabled: SwitchCompat
    private lateinit var switchLivingOrbOverlay: SwitchCompat
    private lateinit var seekBarBackgroundOrbSize: SeekBar
    private lateinit var tvBackgroundOrbSizeValue: TextView
    private lateinit var switchBackgroundOverlayPassThrough: SwitchCompat
    private lateinit var switchDynamicIsland: SwitchCompat
    private lateinit var seekBarIslandWidth: SeekBar
    private lateinit var tvIslandWidthValue: TextView
    private lateinit var seekBarIslandHeight: SeekBar
    private lateinit var tvIslandHeightValue: TextView
    private lateinit var btnResetIslandSize: MaterialButton
    private lateinit var radioOverlayMode: RadioGroup
    private lateinit var spinnerOverlayEdge: Spinner

    private lateinit var btnSaveSettings: MaterialButton
    private lateinit var btnTopSave: MaterialButton
    private lateinit var tvSaveFeedback: TextView
    private lateinit var rvAvatarGallery: androidx.recyclerview.widget.RecyclerView
    private lateinit var avatarAdapter: AvatarSelectionAdapter
    private var isApplyingProgrammaticSelection = false

    private val avatarCatalog = listOf(
        AvatarItem("Droid", "Droid", "Assistant Droid"),
        AvatarItem("Grok Bot", "Grok Bot", "Classy Cyber Bot"),
        AvatarItem("Grok Chibi", "Grok Chibi", "Kawaii Chibi Bot"),
        AvatarItem("Cat", "Cat", "Cute Cyber Cat"),
        AvatarItem("Ghost", "Ghost", "Friendly Ghost"),
        AvatarItem("Alien", "Alien", "Cosmic Alien"),
        AvatarItem("Flower", "Flower", "Blooming Flower"),
        AvatarItem("Star", "Star", "Sparkling Star"),
        AvatarItem("Cloud", "Cloud", "Fluffy Cloud"),
        AvatarItem("Drop", "Drop", "Energy Drop"),
        AvatarItem("Blob", "Blob", "Jelly Blob"),
        AvatarItem("Mech", "Mech", "Armored Mech"),
        AvatarItem("Classic", "Classic", "Holo Sphere"),
        AvatarItem("Neon", "Neon", "Electric Rings"),
        AvatarItem("Cosmic", "Cosmic", "Cosmic Pulsar"),
        AvatarItem("Minimal", "Minimal", "Minimal Rings"),
        AvatarItem("Pixel", "Pixel", "Retro 8-Bit Bot"),
        AvatarItem("Hexagon", "Hexagon", "Cyber Hex"),
        AvatarItem("Triangle", "Triangle", "Delta Prism"),
        AvatarItem("Circle", "Circle", "Aura Circle"),
        AvatarItem("Square", "Square", "Nano Cube"),
        AvatarItem("Pebble", "Pebble", "Smooth Pebble"),
        AvatarItem("Pill", "Pill", "Cyber Capsule"),
        AvatarItem("Puddle", "Puddle", "Splash Puddle")
    )

    private val styleValues = avatarCatalog.map { it.id }
    private val soundProfileValues = listOf(
        "Cyber Neon", "Cute Chibi", "Deep Mech", "Hyper Pulse", "Soft Ambient", "Retro 8-Bit"
    )
    private val speedValues = listOf("Slow", "Normal", "Fast")
    private val themeValues = listOf("Blue", "Purple", "Green", "Pink", "Orange")
    private val edgeValues = listOf("right", "left", "top", "bottom")
    private val stateOptions = AvatarState.values().toList()

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeManager.applyTheme(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_overlay_avatar)
        ThemeManager.applyDynamicBackground(findViewById(R.id.overlayAvatarRoot))

        dataStore = AvatarSettingsDataStore(this)

        initViews()
        setupListeners()
        loadInitialData()
        setupAvatarGrid()
    }

    private fun initViews() {
        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }

        previewAvatarView = findViewById(R.id.previewAvatarView)
        spinnerPreviewState = findViewById(R.id.spinnerPreviewState)

        seekBarAvatarSize = findViewById(R.id.seekBarAvatarSize)
        tvAvatarSizePercent = findViewById(R.id.tvAvatarSizePercent)

        spinnerAvatarStyle = findViewById(R.id.spinnerAvatarStyle)
        spinnerSoundProfile = findViewById(R.id.spinnerSoundProfile)
        spinnerAnimationSpeed = findViewById(R.id.spinnerAnimationSpeed)
        spinnerColorTheme = findViewById(R.id.spinnerColorTheme)

        switchParticleAnimation = findViewById(R.id.switchParticleAnimation)
        switchAudioWaveform = findViewById(R.id.switchAudioWaveform)
        switchShowStatusText = findViewById(R.id.switchShowStatusText)
        switchReduceMotion = findViewById(R.id.switchReduceMotion)

        switchAudioFeedback = findViewById(R.id.switchAudioFeedback)
        switchHapticFeedback = findViewById(R.id.switchHapticFeedback)

        btnPreviewIdle = findViewById(R.id.btnPreviewIdle)
        btnPreviewWorking = findViewById(R.id.btnPreviewWorking)
        btnPreviewSpeaking = findViewById(R.id.btnPreviewSpeaking)
        btnPreviewSuccess = findViewById(R.id.btnPreviewSuccess)

        switchOverlayEnabled = findViewById(R.id.switchOverlayEnabled)
        switchLivingOrbOverlay = findViewById(R.id.switchLivingOrbOverlay)
        seekBarBackgroundOrbSize = findViewById(R.id.seekBarBackgroundOrbSize)
        tvBackgroundOrbSizeValue = findViewById(R.id.tvBackgroundOrbSizeValue)
        switchBackgroundOverlayPassThrough = findViewById(R.id.switchBackgroundOverlayPassThrough)
        switchDynamicIsland = findViewById(R.id.switchDynamicIsland)
        seekBarIslandWidth = findViewById(R.id.seekBarIslandWidth)
        tvIslandWidthValue = findViewById(R.id.tvIslandWidthValue)
        seekBarIslandHeight = findViewById(R.id.seekBarIslandHeight)
        tvIslandHeightValue = findViewById(R.id.tvIslandHeightValue)
        btnResetIslandSize = findViewById(R.id.btnResetIslandSize)
        radioOverlayMode = findViewById(R.id.radioOverlayMode)
        spinnerOverlayEdge = findViewById(R.id.spinnerOverlayEdge)

        btnSaveSettings = findViewById(R.id.btnSaveSettings)
        btnTopSave = findViewById(R.id.btnTopSave)
        tvSaveFeedback = findViewById(R.id.tvSaveFeedback)
        rvAvatarGallery = findViewById(R.id.rvAvatarGallery)

        // Setup style spinner with complete catalog
        val styleNames = avatarCatalog.map { it.name }
        val styleAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, styleNames)
        spinnerAvatarStyle.adapter = styleAdapter

        // Setup preview state spinner
        val stateNames = stateOptions.map { it.displayName }
        val stateAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, stateNames)
        spinnerPreviewState.adapter = stateAdapter
    }

    private fun loadInitialData() {
        lifecycleScope.launch {
            val initial = dataStore.loadCurrentSettings()

            val currentScale = initial.avatarScalePercent.coerceIn(50, 150)
            seekBarAvatarSize.progress = currentScale - 50
            tvAvatarSizePercent.text = "$currentScale%"
            previewAvatarView.avatarScaleFactor = currentScale / 100f

            previewAvatarView.setAvatarStyle(initial.avatarStyle)
            if (::avatarAdapter.isInitialized) {
                avatarAdapter.setSelected(initial.avatarStyle)
            }

            isApplyingProgrammaticSelection = true
            spinnerAvatarStyle.setSelection(styleValues.indexOf(initial.avatarStyle).coerceAtLeast(0))
            isApplyingProgrammaticSelection = false
            spinnerSoundProfile.setSelection(soundProfileValues.indexOf(initial.soundProfile).coerceAtLeast(0))
            spinnerAnimationSpeed.setSelection(speedValues.indexOf(initial.animationSpeed).coerceAtLeast(0))
            spinnerColorTheme.setSelection(themeValues.indexOf(initial.colorTheme).coerceAtLeast(0))

            switchParticleAnimation.isChecked = initial.particleAnimation
            switchAudioWaveform.isChecked = initial.audioWaveform
            switchShowStatusText.isChecked = initial.showStatusText
            switchReduceMotion.isChecked = initial.reduceMotion

            switchAudioFeedback.isChecked = initial.audioFeedback
            switchHapticFeedback.isChecked = initial.hapticFeedback

            isApplyingProgrammaticSelection = true
            switchOverlayEnabled.isChecked = initial.overlayEnabled
            switchLivingOrbOverlay.isChecked = initial.livingOrbOverlayEnabled
            val bgOrbScale = initial.backgroundOverlayScalePercent.coerceIn(35, 140)
            seekBarBackgroundOrbSize.progress = bgOrbScale - 35
            tvBackgroundOrbSizeValue.text = "$bgOrbScale%"
            switchBackgroundOverlayPassThrough.isChecked = initial.backgroundOverlayPassThrough
            switchDynamicIsland.isChecked = initial.dynamicIslandEnabled
            isApplyingProgrammaticSelection = false

            val widthDp = initial.dynamicIslandWidthDp.coerceIn(116, 260)
            val heightDp = initial.dynamicIslandHeightDp.coerceIn(36, 72)
            isApplyingProgrammaticSelection = true
            seekBarIslandWidth.progress = widthDp - 116
            tvIslandWidthValue.text = "${widthDp}dp"
            seekBarIslandHeight.progress = heightDp - 36
            tvIslandHeightValue.text = "${heightDp}dp"
            isApplyingProgrammaticSelection = false

            radioOverlayMode.check(if (preferences.taskOverlayMode == "working") R.id.rbOverlayWorking else R.id.rbOverlayAlways)
            spinnerOverlayEdge.setSelection(edgeValues.indexOf(preferences.taskOverlayEdge).coerceAtLeast(0))

            previewAvatarView.setState(AvatarState.LISTENING)
            spinnerPreviewState.setSelection(stateOptions.indexOf(AvatarState.LISTENING).coerceAtLeast(0))
        }
    }

    private fun setupListeners() {
        spinnerPreviewState.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                stateOptions.getOrNull(position)?.let { previewAvatarView.setState(it) }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        val previewUpdateListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (isApplyingProgrammaticSelection) return
                applyLivePreview()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        spinnerAvatarStyle.onItemSelectedListener = previewUpdateListener
        spinnerAnimationSpeed.onItemSelectedListener = previewUpdateListener
        spinnerColorTheme.onItemSelectedListener = previewUpdateListener

        spinnerSoundProfile.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val profile = soundProfileValues.getOrNull(position) ?: "Cyber Neon"
                preferences.avatarSoundProfile = profile
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        // Live Audio Audition & Preview buttons
        btnPreviewIdle.setOnClickListener {
            val profile = soundProfileValues.getOrNull(spinnerSoundProfile.selectedItemPosition) ?: "Cyber Neon"
            GrokBotSoundManager.getInstance(this).playPreviewSound("idle", profile)
            previewAvatarView.setState(AvatarState.IDLE)
            previewAvatarView.triggerSpin360()
            spinnerPreviewState.setSelection(stateOptions.indexOf(AvatarState.IDLE).coerceAtLeast(0))
        }

        btnPreviewWorking.setOnClickListener {
            val profile = soundProfileValues.getOrNull(spinnerSoundProfile.selectedItemPosition) ?: "Cyber Neon"
            GrokBotSoundManager.getInstance(this).playPreviewSound("working", profile)
            previewAvatarView.setState(AvatarState.THINKING)
            previewAvatarView.triggerSpin360()
            spinnerPreviewState.setSelection(stateOptions.indexOf(AvatarState.THINKING).coerceAtLeast(0))
        }

        btnPreviewSpeaking.setOnClickListener {
            val profile = soundProfileValues.getOrNull(spinnerSoundProfile.selectedItemPosition) ?: "Cyber Neon"
            GrokBotSoundManager.getInstance(this).playPreviewSound("speaking", profile)
            previewAvatarView.setState(AvatarState.SPEAKING)
            previewAvatarView.triggerSpin360()
            spinnerPreviewState.setSelection(stateOptions.indexOf(AvatarState.SPEAKING).coerceAtLeast(0))
        }

        btnPreviewSuccess.setOnClickListener {
            val profile = soundProfileValues.getOrNull(spinnerSoundProfile.selectedItemPosition) ?: "Cyber Neon"
            GrokBotSoundManager.getInstance(this).playPreviewSound("success", profile)
            previewAvatarView.setState(AvatarState.SUCCESS)
            previewAvatarView.triggerSpin360()
            spinnerPreviewState.setSelection(stateOptions.indexOf(AvatarState.SUCCESS).coerceAtLeast(0))
        }

        previewAvatarView.setOnClickListener {
            previewAvatarView.triggerSpin360()
        }

        seekBarAvatarSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val percent = (progress + 50).coerceIn(50, 150)
                tvAvatarSizePercent.text = "$percent%"
                previewAvatarView.avatarScaleFactor = percent / 100f
                preferences.avatarScalePercent = percent
                if (fromUser) {
                    com.jarvis.assistant.background.JarvisConversationService.refreshOverlayAvatar()
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        seekBarIslandWidth.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val widthDp = (progress + 116).coerceIn(116, 260)
                tvIslandWidthValue.text = "${widthDp}dp"
                if (fromUser && !isApplyingProgrammaticSelection) {
                    preferences.dynamicIslandWidthDp = widthDp
                    com.jarvis.assistant.background.VoiceSessionService.refreshOverlay()
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                applyLivePreview()
            }
        })

        seekBarIslandHeight.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val heightDp = (progress + 36).coerceIn(36, 72)
                tvIslandHeightValue.text = "${heightDp}dp"
                if (fromUser && !isApplyingProgrammaticSelection) {
                    preferences.dynamicIslandHeightDp = heightDp
                    com.jarvis.assistant.background.VoiceSessionService.refreshOverlay()
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                applyLivePreview()
            }
        })

        btnResetIslandSize.setOnClickListener {
            seekBarIslandWidth.progress = 160 - 116
            seekBarIslandHeight.progress = 46 - 36
            tvIslandWidthValue.text = "160dp"
            tvIslandHeightValue.text = "46dp"
            preferences.dynamicIslandWidthDp = 160
            preferences.dynamicIslandHeightDp = 46
            com.jarvis.assistant.background.VoiceSessionService.refreshOverlay()
            applyLivePreview()
        }

        switchParticleAnimation.setOnCheckedChangeListener { _, _ -> applyLivePreview() }
        switchAudioWaveform.setOnCheckedChangeListener { _, _ -> applyLivePreview() }
        switchShowStatusText.setOnCheckedChangeListener { _, _ -> applyLivePreview() }
        switchReduceMotion.setOnCheckedChangeListener { _, _ -> applyLivePreview() }
        seekBarBackgroundOrbSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val bgPercent = (progress + 35).coerceIn(35, 140)
                tvBackgroundOrbSizeValue.text = "$bgPercent%"
                if (fromUser && !isApplyingProgrammaticSelection) {
                    preferences.backgroundOverlayScalePercent = bgPercent
                    com.jarvis.assistant.ui.agent.TaskProgressOverlay.refreshIfAttached()
                    com.jarvis.assistant.background.JarvisConversationService.refreshOverlayAvatar()
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                applyLivePreview()
            }
        })
        switchBackgroundOverlayPassThrough.setOnCheckedChangeListener { _, isChecked ->
            if (isApplyingProgrammaticSelection) return@setOnCheckedChangeListener
            preferences.isBackgroundOverlayPassThrough = isChecked
            com.jarvis.assistant.ui.agent.TaskProgressOverlay.refreshIfAttached()
            applyLivePreview()
        }
        switchLivingOrbOverlay.setOnCheckedChangeListener { _, isChecked ->
            if (isApplyingProgrammaticSelection) return@setOnCheckedChangeListener
            com.jarvis.assistant.orb.LivingOrbCoordinator.controller.updateSettings {
                it.copy(livingOrbBackgroundOverlay = isChecked)
            }
            com.jarvis.assistant.background.JarvisConversationService.refreshOverlayAvatar()
            applyLivePreview()
        }

        btnSaveSettings.setOnClickListener { saveAndApplySettings() }
        btnTopSave.setOnClickListener { saveAndApplySettings() }
    }

    private fun applyLivePreview() {
        val selectedStyle = styleValues.getOrNull(spinnerAvatarStyle.selectedItemPosition) ?: "Droid"
        val selectedSpeed = speedValues.getOrNull(spinnerAnimationSpeed.selectedItemPosition) ?: "Normal"
        val selectedTheme = themeValues.getOrNull(spinnerColorTheme.selectedItemPosition) ?: "Blue"
        val scalePercent = (seekBarAvatarSize.progress + 50).coerceIn(50, 150)
        val bgOrbScalePercent = (seekBarBackgroundOrbSize.progress + 35).coerceIn(35, 140)
        val bgPassThrough = switchBackgroundOverlayPassThrough.isChecked
        val islandWidthDp = (seekBarIslandWidth.progress + 116).coerceIn(116, 260)
        val islandHeightDp = (seekBarIslandHeight.progress + 36).coerceIn(36, 72)

        preferences.avatarStyle = selectedStyle
        preferences.taskOverlayAvatar = selectedStyle
        preferences.avatarAnimationSpeed = selectedSpeed
        preferences.avatarColorTheme = selectedTheme
        preferences.isParticleAnimationEnabled = switchParticleAnimation.isChecked
        preferences.isAudioWaveformEnabled = switchAudioWaveform.isChecked
        preferences.isShowStatusTextEnabled = switchShowStatusText.isChecked
        preferences.isReduceMotionEnabled = switchReduceMotion.isChecked
        preferences.avatarScalePercent = scalePercent
        preferences.backgroundOverlayScalePercent = bgOrbScalePercent
        preferences.isBackgroundOverlayPassThrough = bgPassThrough
        preferences.dynamicIslandWidthDp = islandWidthDp
        preferences.dynamicIslandHeightDp = islandHeightDp

        if (::avatarAdapter.isInitialized) {
            avatarAdapter.setSelected(selectedStyle)
        }
        previewAvatarView.setAvatarStyle(selectedStyle)
        previewAvatarView.invalidate()
        com.jarvis.assistant.ui.agent.TaskProgressOverlay.refreshIfAttached()
        com.jarvis.assistant.background.JarvisConversationService.refreshOverlayAvatar()
        com.jarvis.assistant.background.VoiceSessionService.refreshOverlay()

        // Auto-save asynchronously so selection is immediately usable
        lifecycleScope.launch {
            val currentSettings = dataStore.loadCurrentSettings()
            dataStore.saveSettings(currentSettings.copy(
                avatarStyle = selectedStyle,
                animationSpeed = selectedSpeed,
                colorTheme = selectedTheme,
                particleAnimation = switchParticleAnimation.isChecked,
                audioWaveform = switchAudioWaveform.isChecked,
                showStatusText = switchShowStatusText.isChecked,
                reduceMotion = switchReduceMotion.isChecked,
                avatarScalePercent = scalePercent,
                dynamicIslandWidthDp = islandWidthDp,
                dynamicIslandHeightDp = islandHeightDp,
                livingOrbOverlayEnabled = switchLivingOrbOverlay.isChecked,
                backgroundOverlayScalePercent = bgOrbScalePercent,
                backgroundOverlayPassThrough = bgPassThrough
            ))
        }
    }

    private fun saveAndApplySettings() {
        btnSaveSettings.isEnabled = false
        btnTopSave.isEnabled = false

        val selectedStyle = styleValues.getOrNull(spinnerAvatarStyle.selectedItemPosition) ?: "Droid"
        val selectedSoundProfile = soundProfileValues.getOrNull(spinnerSoundProfile.selectedItemPosition) ?: "Cyber Neon"
        val selectedSpeed = speedValues.getOrNull(spinnerAnimationSpeed.selectedItemPosition) ?: "Normal"
        val selectedTheme = themeValues.getOrNull(spinnerColorTheme.selectedItemPosition) ?: "Blue"
        val selectedEdge = edgeValues.getOrNull(spinnerOverlayEdge.selectedItemPosition) ?: "right"
        val isWorkingMode = radioOverlayMode.checkedRadioButtonId == R.id.rbOverlayWorking
        val scalePercent = (seekBarAvatarSize.progress + 50).coerceIn(50, 150)
        val bgOrbScalePercent = (seekBarBackgroundOrbSize.progress + 35).coerceIn(35, 140)
        val bgPassThrough = switchBackgroundOverlayPassThrough.isChecked

        val islandWidthDp = (seekBarIslandWidth.progress + 116).coerceIn(116, 260)
        val islandHeightDp = (seekBarIslandHeight.progress + 36).coerceIn(36, 72)

        val newSettings = AvatarSettings(
            avatarStyle = selectedStyle,
            soundProfile = selectedSoundProfile,
            animationSpeed = selectedSpeed,
            colorTheme = selectedTheme,
            particleAnimation = switchParticleAnimation.isChecked,
            audioWaveform = switchAudioWaveform.isChecked,
            audioFeedback = switchAudioFeedback.isChecked,
            hapticFeedback = switchHapticFeedback.isChecked,
            showStatusText = switchShowStatusText.isChecked,
            reduceMotion = switchReduceMotion.isChecked,
            dynamicIslandEnabled = switchDynamicIsland.isChecked,
            overlayEnabled = switchOverlayEnabled.isChecked,
            livingOrbOverlayEnabled = switchLivingOrbOverlay.isChecked,
            backgroundOverlayScalePercent = bgOrbScalePercent,
            backgroundOverlayPassThrough = bgPassThrough,
            avatarScalePercent = scalePercent,
            dynamicIslandWidthDp = islandWidthDp,
            dynamicIslandHeightDp = islandHeightDp
        )

        lifecycleScope.launch {
            val result = dataStore.saveSettings(newSettings)
            btnSaveSettings.isEnabled = true
            btnTopSave.isEnabled = true

            if (result.isSuccess) {
                preferences.taskOverlayAvatar = selectedStyle
                preferences.avatarStyle = selectedStyle
                preferences.taskOverlayMode = if (isWorkingMode) "working" else "always"
                preferences.taskOverlayEdge = selectedEdge
                preferences.isTaskOverlayEnabled = switchOverlayEnabled.isChecked
                preferences.isDynamicIslandEnabled = switchDynamicIsland.isChecked
                preferences.isLivingOrbOverlayEnabled = switchLivingOrbOverlay.isChecked
                preferences.backgroundOverlayScalePercent = bgOrbScalePercent
                preferences.isBackgroundOverlayPassThrough = bgPassThrough
                com.jarvis.assistant.orb.LivingOrbCoordinator.controller.updateSettings {
                    it.copy(livingOrbBackgroundOverlay = switchLivingOrbOverlay.isChecked)
                }
                preferences.avatarScalePercent = scalePercent
                preferences.dynamicIslandWidthDp = islandWidthDp
                preferences.dynamicIslandHeightDp = islandHeightDp

                previewAvatarView.setAvatarStyle(selectedStyle)
                previewAvatarView.triggerSpin360()
                previewAvatarView.invalidate()
                com.jarvis.assistant.ui.agent.TaskProgressOverlay.refreshIfAttached()
                com.jarvis.assistant.background.JarvisConversationService.refreshOverlayAvatar()
                com.jarvis.assistant.background.VoiceSessionService.refreshOverlay()

                tvSaveFeedback.visibility = View.VISIBLE
                tvSaveFeedback.text = "✓ Settings saved and applied successfully!"
                tvSaveFeedback.setTextColor(android.graphics.Color.parseColor("#00E676"))

                Snackbar.make(findViewById(R.id.overlayAvatarRoot), "Overlay Avatar settings saved successfully!", Snackbar.LENGTH_SHORT).show()
            } else {
                tvSaveFeedback.visibility = View.VISIBLE
                tvSaveFeedback.text = "⚠ Failed to save settings: ${result.exceptionOrNull()?.message}"
                tvSaveFeedback.setTextColor(android.graphics.Color.parseColor("#FF1744"))
            }
        }
    }

    private fun setupAvatarGrid() {
        rvAvatarGallery.layoutManager = androidx.recyclerview.widget.GridLayoutManager(this, 3)
        val currentStyle = preferences.taskOverlayAvatar.ifBlank { preferences.avatarStyle }
        avatarAdapter = AvatarSelectionAdapter(avatarCatalog, currentStyle) { item ->
            applyAvatarSelection(item.id)
        }
        rvAvatarGallery.adapter = avatarAdapter
    }

    private fun applyAvatarSelection(name: String) {
        val cleanName = name.trim()
        preferences.taskOverlayAvatar = cleanName
        preferences.avatarStyle = cleanName

        if (::avatarAdapter.isInitialized) {
            avatarAdapter.setSelected(cleanName)
        }

        val matchedStyleIdx = styleValues.indexOfFirst { it.equals(cleanName, ignoreCase = true) }
        if (matchedStyleIdx >= 0) {
            isApplyingProgrammaticSelection = true
            spinnerAvatarStyle.setSelection(matchedStyleIdx)
            isApplyingProgrammaticSelection = false
        }

        previewAvatarView.setAvatarStyle(cleanName)
        previewAvatarView.invalidate()

        // Immediately update floating overlay & Dynamic Island on screen
        com.jarvis.assistant.background.JarvisConversationService.refreshOverlayAvatar()
        com.jarvis.assistant.background.VoiceSessionService.refreshOverlay()

        // Immediately persist settings asynchronously so user does not have to press save button
        lifecycleScope.launch {
            val currentSettings = dataStore.loadCurrentSettings()
            dataStore.saveSettings(currentSettings.copy(avatarStyle = cleanName))
        }

        Snackbar.make(
            findViewById(R.id.overlayAvatarRoot),
            "✓ Avatar selected: ${cleanName.replaceFirstChar { it.uppercase() }}",
            Snackbar.LENGTH_SHORT
        ).show()
    }
}
