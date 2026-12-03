package com.jarvis.assistant.ui.video

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.tabs.TabLayout
import com.jarvis.assistant.R
import com.jarvis.assistant.automation.video.motion.AssetManifestItem
import com.jarvis.assistant.automation.video.motion.AssetStatus
import com.jarvis.assistant.automation.video.motion.AudioTrackClip
import com.jarvis.assistant.automation.video.motion.AudioTrackRole
import com.jarvis.assistant.automation.video.motion.EditorCommandHistory
import com.jarvis.assistant.automation.video.motion.MotionProjectBundle
import com.jarvis.assistant.automation.video.motion.MotionVisualTheme
import com.jarvis.assistant.automation.video.motion.MusicGenre
import com.jarvis.assistant.automation.video.motion.PipelineStage
import com.jarvis.assistant.automation.video.motion.PreUploadedAsset
import com.jarvis.assistant.automation.video.motion.StoryboardScene
import com.jarvis.assistant.automation.video.motion.StudioInputMode
import com.jarvis.assistant.automation.video.motion.TimelineTrackType
import com.jarvis.assistant.automation.video.motion.VideoAspectRatio
import com.jarvis.assistant.automation.video.motion.VideoCreationCoordinator
import com.jarvis.assistant.automation.video.motion.VideoErrorRecord
import com.jarvis.assistant.automation.video.motion.VideoGenerationRequest
import com.jarvis.assistant.automation.video.motion.VideoPlatform
import com.jarvis.assistant.automation.video.motion.VideoProjectMetadata
import com.jarvis.assistant.automation.video.motion.VoiceEngineMode
import com.jarvis.assistant.databinding.ActivityVideoCreationStudioBinding
import com.jarvis.assistant.databinding.ItemAssetManifestBinding
import com.jarvis.assistant.databinding.ItemAudioClipBinding
import com.jarvis.assistant.databinding.ItemMotionSceneBinding
import com.jarvis.assistant.databinding.ItemPreUploadImageBinding
import com.jarvis.assistant.databinding.ItemVideoProjectBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Collections
import java.util.UUID

/**
 * JARVIS Autonomous AI Motion Graphics Production Studio.
 */
class VideoCreationStudioActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TOPIC = "extra_video_topic"
        const val EXTRA_SCRIPT = "extra_video_script"
        const val EXTRA_DURATION = "extra_video_duration"
        const val EXTRA_LANG = "extra_video_lang"
        const val EXTRA_AUTO_RUN = "extra_video_auto_run"

        fun start(
            context: Context,
            topic: String? = null,
            script: String? = null,
            durationSec: Int = 90,
            language: String = "bn",
            autoRun: Boolean = false
        ) {
            val intent = Intent(context, VideoCreationStudioActivity::class.java).apply {
                if (!topic.isNullOrBlank()) putExtra(EXTRA_TOPIC, topic)
                if (!script.isNullOrBlank()) putExtra(EXTRA_SCRIPT, script)
                putExtra(EXTRA_DURATION, durationSec)
                putExtra(EXTRA_LANG, language)
                putExtra(EXTRA_AUTO_RUN, autoRun)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    private lateinit var binding: ActivityVideoCreationStudioBinding
    private val coordinator by lazy { VideoCreationCoordinator.getInstance(this) }
    private val openRouterController by lazy {
        OpenRouterSettingsController(this, binding, coordinator.aiManager, lifecycleScope) {
            refreshHeaderAndBanner()
        }
    }
    private val externalProvidersController by lazy {
        ExternalProvidersController(this, binding) {
            refreshHeaderAndBanner()
        }
    }
    private val editorHistory = EditorCommandHistory()

    private var activeBundle: MotionProjectBundle? = null
    private var activeVideoPath: String? = null
    private var selectedSceneIndex: Int = 0
    private var selectedLayerId: String? = null
    private var selectedInputMode: StudioInputMode = StudioInputMode.TEXT_TO_VIDEO
    private var pendingImportAssetId: String? = null
    private var pendingReplaceAudioClipId: String? = null
    private var pendingCustomAudioRole: AudioTrackRole = AudioTrackRole.EXTRA
    private var selectedSourceAudioUri: Uri? = null
    private var selectedSourceAudioName: String? = null
    private var selectedSourceVideoUri: Uri? = null
    private var selectedSourceVideoName: String? = null
    private val preUploadedAssets = mutableListOf<PreUploadedAsset>()

    private var previewAudioPlayer: MediaPlayer? = null
    private var playingClipId: String? = null
    private var isScriptExpanded = false
    private var isUserScrubbing = false
    private var isGeneratingNow = false
    private var baseFabBottomMargin = 0
    private var currentSpeedIndex = 1
    private var lastStudioTabIndex = 0
    private val playbackSpeeds = floatArrayOf(0.5f, 1.0f, 1.5f, 2.0f)

    private val pickMediaLauncher = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        val assetId = pendingImportAssetId ?: return@registerForActivityResult
        pendingImportAssetId = null
        if (uri != null) {
            handlePickedMediaUri(assetId, uri, confirmOverwrite = false)
        }
    }

    private val batchImportAssetsLauncher =
        registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
            val bundle = activeBundle ?: return@registerForActivityResult
            if (uris.isNullOrEmpty()) return@registerForActivityResult
            editorHistory.pushSnapshot(bundle, "Batch Import Assets")
            lifecycleScope.launch {
                val assetsDir = coordinator.repository.getAssetsDir(bundle.metadata.projectId)
                val importedCount = coordinator.assetDispatcher.importMultipleAssetsIntoScenes(bundle, uris, assetsDir)
                persistActiveBundle()
                bindBundleToUi(bundle)
                Toast.makeText(
                    this@VideoCreationStudioActivity,
                    "Imported $importedCount asset(s) onto timeline scenes",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

    private val pickPreUploadsLauncher =
        registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
            if (uris.isNullOrEmpty()) return@registerForActivityResult
            var added = 0
            val existingUris = preUploadedAssets.map { it.uriString }.toSet()
            uris.forEach { uri ->
                val str = uri.toString()
                if (str !in existingUris) {
                    val name = queryDisplayName(uri) ?: "Image ${preUploadedAssets.size + 1}"
                    preUploadedAssets.add(
                        PreUploadedAsset(
                            id = "pre_${UUID.randomUUID().toString().take(8)}",
                            uriString = str,
                            displayName = name,
                            label = name.substringBeforeLast('.'),
                            isSelected = true
                        )
                    )
                    added++
                }
            }
            if (added > 0) {
                refreshPreUploadsUi()
                Toast.makeText(this, "$added image(s) ready for AI scenes", Toast.LENGTH_SHORT).show()
            }
        }

    private val pickSourceAudioLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            selectedSourceAudioUri = uri
            selectedSourceAudioName = queryDisplayName(uri) ?: "Uploaded Audio Track"
            selectedInputMode = StudioInputMode.AUDIO_TO_VIDEO
            binding.chipModeAudioToVideo.isChecked = true
            refreshSourceAudioUi()
            Toast.makeText(this, "Audio loaded (Audio-to-Video) — tap Generate Video anytime", Toast.LENGTH_SHORT).show()
        }

    private val pickSourceVideoLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            selectedSourceVideoUri = uri
            selectedSourceVideoName = queryDisplayName(uri) ?: "Source Video Clip"
            selectedInputMode = StudioInputMode.VIDEO_TO_VIDEO
            binding.chipModeVideoToVideo.isChecked = true
            refreshSourceVideoUi()
            Toast.makeText(this, "Source video loaded (Video-to-Video mode)", Toast.LENGTH_SHORT).show()
        }

    private val replaceClipAudioLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val clipId = pendingReplaceAudioClipId ?: return@registerForActivityResult
            pendingReplaceAudioClipId = null
            val bundle = activeBundle ?: return@registerForActivityResult
            if (uri != null) {
                val label = queryDisplayName(uri)?.substringBeforeLast('.')
                lifecycleScope.launch {
                    val (ok, msg) = coordinator.replaceAudioClip(bundle, clipId, uri, label)
                    Toast.makeText(this@VideoCreationStudioActivity, msg, Toast.LENGTH_SHORT).show()
                    if (ok) bindBundleToUi(bundle)
                }
            }
        }

    private val addCustomAudioLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val bundle = activeBundle ?: return@registerForActivityResult
            if (uri == null) return@registerForActivityResult
            val role = pendingCustomAudioRole
            val label = queryDisplayName(uri)?.substringBeforeLast('.') ?: "Custom ${role.displayName}"
            val startMs = binding.motionPreviewView.getCurrentTimelineMs().coerceAtLeast(0L)
            lifecycleScope.launch {
                val clip = coordinator.addCustomAudioClip(bundle, role, label, startMs, uri)
                if (clip != null) {
                    bindBundleToUi(bundle)
                    Toast.makeText(this@VideoCreationStudioActivity, "Added '$label' to ${role.displayName}", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this@VideoCreationStudioActivity, "Could not decode selected audio", Toast.LENGTH_SHORT).show()
                }
            }
        }

    private val preUploadAdapter = PreUploadAssetsAdapter(
        onEditLabel = { asset -> promptEditPreUploadLabel(asset) },
        onToggleInclude = { asset, checked ->
            asset.isSelected = checked
            refreshPreUploadsSummary()
        },
        onRemove = { asset ->
            preUploadedAssets.removeAll { it.id == asset.id }
            refreshPreUploadsUi()
        },
        decodeThumbnail = { uriStr -> decodeSampledBitmap(Uri.parse(uriStr), 240, 180) }
    )

    private val recentProjectsAdapter = RecentProjectsAdapter { project ->
        lifecycleScope.launch {
            val loaded = coordinator.loadBundleIntoStudio(project.projectId)
            if (loaded != null) {
                bindBundleToUi(loaded)
                selectStudioTab(1)
            }
        }
    }

    private val sceneAdapter = SceneTimelineAdapter(
        onMoveUp = { idx -> swapScenes(idx, idx - 1) },
        onMoveDown = { idx -> swapScenes(idx, idx + 1) },
        onPreviewJump = { scene ->
            binding.motionPreviewView.seekToMs(scene.startMs)
            binding.motionPreviewView.play()
        },
        onEdit = { scene -> openSceneEditor(scene) }
    )

    private val assetAdapter = AssetManifestAdapter(
        onCopyPrompt = { item ->
            coordinator.assetDispatcher.copyPromptToClipboard(item.prompt)
            Toast.makeText(this, "Asset prompt copied", Toast.LENGTH_SHORT).show()
        },
        onToggleRequired = { item ->
            item.isRequired = !item.isRequired
            persistActiveBundle()
        },
        onRegenerate = { item -> handleRegenerateAsset(item, confirmOverwrite = false) },
        onImportClick = { item ->
            pendingImportAssetId = item.assetId
            pickMediaLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
    )

    private val audioTracksAdapter = AudioTracksAdapter(
        onPlayToggle = { clip -> togglePreviewClipAudio(clip) },
        onMuteToggle = { clip ->
            val bundle = activeBundle ?: return@AudioTracksAdapter
            clip.muted = !clip.muted
            lifecycleScope.launch {
                coordinator.remixBundleAudio(bundle)
                bindBundleToUi(bundle)
            }
        },
        onReplace = { clip ->
            pendingReplaceAudioClipId = clip.clipId
            replaceClipAudioLauncher.launch(arrayOf("audio/*"))
        },
        onDelete = { clip ->
            val bundle = activeBundle ?: return@AudioTracksAdapter
            if (playingClipId == clip.clipId) stopClipAudioPreview()
            lifecycleScope.launch {
                val ok = coordinator.deleteAudioClip(bundle, clip.clipId)
                if (ok) {
                    bindBundleToUi(bundle)
                    Toast.makeText(this@VideoCreationStudioActivity, "Removed '${clip.label}'", Toast.LENGTH_SHORT).show()
                }
            }
        },
        isClipPlaying = { clipId -> playingClipId == clipId }
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityVideoCreationStudioBinding.inflate(layoutInflater)
        setContentView(binding.root)

        baseFabBottomMargin = (binding.fabGenerateVideo.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin ?: 20

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarLayout.setPadding(0, sys.top, 0, 0)
            binding.studioScrollView.setPadding(0, 0, 0, sys.bottom + 104)
            binding.fabGenerateVideo.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                bottomMargin = baseFabBottomMargin + sys.bottom
            }
            insets
        }

        setupTabsAndToolbar()
        setupListsAndMixer()
        setupListeners()
        openRouterController.init()
        externalProvidersController.init()
        refreshHeaderAndBanner()
        refreshPreUploadsUi()
        refreshSourceAudioUi()
        refreshSourceVideoUi()
        refreshUndoRedoUi()
        observeFlows()
        loadRecentProjects()
        applyLaunchIntent()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopClipAudioPreview()
        binding.motionPreviewView.release()
    }

    private fun setupTabsAndToolbar() {
        binding.toolbar.setNavigationOnClickListener { finish() }
        listOf("Brief", "Timeline", "Assets", "Audio", "AI & Keys", "Web Studio").forEach { title ->
            binding.studioTabLayout.addTab(binding.studioTabLayout.newTab().setText(title))
        }
        binding.studioTabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                if (tab.position == 5) {
                    com.jarvis.assistant.ui.web.AutonomousWebsiteStudioActivity.start(this@VideoCreationStudioActivity)
                    binding.studioTabLayout.post {
                        binding.studioTabLayout.getTabAt(lastStudioTabIndex)?.select()
                    }
                } else {
                    lastStudioTabIndex = tab.position
                    showPanel(tab.position)
                }
            }
            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) {
                if (tab.position == 5) {
                    com.jarvis.assistant.ui.web.AutonomousWebsiteStudioActivity.start(this@VideoCreationStudioActivity)
                } else {
                    showPanel(tab.position)
                }
            }
        })
        binding.chipGroupAiSetupSlides.setOnCheckedStateChangeListener { _, checkedIds ->
            when (checkedIds.firstOrNull()) {
                binding.chipSlideStockProviders.id -> showAiSetupSlide(1)
                else -> showAiSetupSlide(0)
            }
        }
        binding.btnQuickOpenRouterTab.setOnClickListener { selectStudioTab(4) }
        binding.btnBannerConfigureOr.setOnClickListener {
            selectStudioTab(4)
            showAiSetupSlide(0)
        }
        binding.btnErrorHistory.setOnClickListener { openErrorHistoryModal() }
        binding.btnBannerOpenErrors.setOnClickListener { openErrorHistoryModal() }
        binding.btnBannerFixWithJarvis.setOnClickListener {
            val latest = coordinator.errorRepository.getLatestUnresolvedError()
            if (latest != null) {
                runAutoRepairAndRetry(latest)
            } else {
                openErrorHistoryModal()
            }
        }
    }

    private fun showAiSetupSlide(slideIndex: Int) {
        binding.layoutSubOpenRouter.visibility = if (slideIndex == 0) View.VISIBLE else View.GONE
        binding.cardStockProvidersSettings.visibility = if (slideIndex == 1) View.VISIBLE else View.GONE
        when (slideIndex) {
            1 -> binding.chipSlideStockProviders.isChecked = true
            else -> binding.chipSlideOpenRouter.isChecked = true
        }
    }

    private fun selectStudioTab(index: Int) {
        val safeIdx = index.coerceIn(0, 4)
        lastStudioTabIndex = safeIdx
        binding.studioTabLayout.getTabAt(safeIdx)?.select()
        showPanel(safeIdx)
    }

    private fun showPanel(index: Int) {
        binding.panelBrief.visibility = if (index == 0) View.VISIBLE else View.GONE
        binding.panelTimeline.visibility = if (index == 1) View.VISIBLE else View.GONE
        binding.panelAssets.visibility = if (index == 2) View.VISIBLE else View.GONE
        binding.panelAudio.visibility = if (index == 3) View.VISIBLE else View.GONE
        binding.panelOpenRouter.visibility = if (index == 4) View.VISIBLE else View.GONE
        if (index != 1) binding.motionPreviewView.pause()
        updateFloatingGenerateButtonVisibility(index)
    }

    private fun updateFloatingGenerateButtonVisibility(tabIndex: Int = binding.studioTabLayout.selectedTabPosition) {
        val showFab = !isGeneratingNow && (tabIndex == 0 || tabIndex == 2)
        if (showFab) binding.fabGenerateVideo.show() else binding.fabGenerateVideo.hide()
    }

    private fun setupListsAndMixer() {
        binding.rvPreUploadedAssets.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvPreUploadedAssets.adapter = preUploadAdapter
        binding.rvRecentProjects.layoutManager = LinearLayoutManager(this)
        binding.rvRecentProjects.adapter = recentProjectsAdapter
        binding.rvTimelineScenes.layoutManager = LinearLayoutManager(this)
        binding.rvTimelineScenes.adapter = sceneAdapter
        binding.rvAssetManifest.layoutManager = LinearLayoutManager(this)
        binding.rvAssetManifest.adapter = assetAdapter
        binding.rvAudioTracks.layoutManager = LinearLayoutManager(this)
        binding.rvAudioTracks.adapter = audioTracksAdapter

        binding.spMusicGenre.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            MusicGenre.entries.map { "${it.displayName} (${it.defaultBpm} BPM)" }
        )
        binding.spMusicGenre.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                val bundle = activeBundle ?: return
                val selectedGenre = MusicGenre.entries[pos]
                if (bundle.creativeDirection.musicGenre != selectedGenre) {
                    bundle.creativeDirection = bundle.creativeDirection.copy(
                        musicGenre = selectedGenre,
                        pacingBpm = selectedGenre.defaultBpm
                    )
                }
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
    }

    private fun setupListeners() {
        binding.btnClearPromptInputs.setOnClickListener {
            if (isGeneratingNow) {
                coordinator.stop()
                isGeneratingNow = false
                binding.btnGenerateVideo.isEnabled = true
            }
            clearStudioInputsAndPrepareFresh(showToast = true)
        }

        binding.btnNewVideoFromResult.setOnClickListener {
            clearStudioInputsAndPrepareFresh(showToast = true)
        }

        binding.btnQuickAiIdea.setOnClickListener {
            val examples = listOf(
                "একটি ডার্ক-নিয়ন টেক ইউটিউব চ্যানেলের জন্য ৯০ সেকেন্ডের AI অটোমেশন এক্সপ্লেইনার ভিডিও",
                "Promo motion trailer for JARVIS Voice AI Android App with kinetic charts & sleek transitions",
                "কম্পিউটার ভিশন ও রোবোটিক্সের ভবিষ্যৎ নিয়ে ডকুমেন্টারি স্টাইল বাংলা ভিডিও",
                "SaaS Product Launch Teaser: 60 seconds punchy typography & electronic pulse"
            )
            binding.etVideoTopic.setText(examples.random())
        }

        binding.layoutToggleScript.setOnClickListener {
            isScriptExpanded = !isScriptExpanded
            binding.etCustomScript.visibility = if (isScriptExpanded) View.VISIBLE else View.GONE
            binding.ivScriptExpandIcon.animate().rotation(if (isScriptExpanded) 90f else 0f).setDuration(180).start()
        }

        binding.chipGroupInputMode.setOnCheckedStateChangeListener { _, checkedIds ->
            selectedInputMode = when (checkedIds.firstOrNull()) {
                binding.chipModeAudioToVideo.id -> StudioInputMode.AUDIO_TO_VIDEO
                binding.chipModeVideoToVideo.id -> StudioInputMode.VIDEO_TO_VIDEO
                else -> StudioInputMode.TEXT_TO_VIDEO
            }
        }

        binding.btnPickSourceAudio.setOnClickListener {
            pickSourceAudioLauncher.launch(arrayOf("audio/*"))
        }

        binding.btnClearSourceAudio.setOnClickListener {
            selectedSourceAudioUri = null
            selectedSourceAudioName = null
            if (selectedInputMode == StudioInputMode.AUDIO_TO_VIDEO) {
                selectedInputMode = StudioInputMode.TEXT_TO_VIDEO
                binding.chipModeTextToVideo.isChecked = true
            }
            refreshSourceAudioUi()
        }

        binding.btnPickSourceVideo.setOnClickListener {
            pickSourceVideoLauncher.launch(arrayOf("video/*"))
        }

        binding.btnClearSourceVideo.setOnClickListener {
            selectedSourceVideoUri = null
            selectedSourceVideoName = null
            if (selectedInputMode == StudioInputMode.VIDEO_TO_VIDEO) {
                selectedInputMode = StudioInputMode.TEXT_TO_VIDEO
                binding.chipModeTextToVideo.isChecked = true
            }
            refreshSourceVideoUi()
        }

        binding.btnPreUploadImages.setOnClickListener {
            pickPreUploadsLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }

        binding.btnBatchImportAssets.setOnClickListener {
            if (activeBundle == null) {
                Toast.makeText(this, "Generate or open a project first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            batchImportAssetsLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }

        binding.btnSearchStockAssets.setOnClickListener {
            val bundle = activeBundle ?: run {
                Toast.makeText(this, "Generate or open a project first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val imagesDir = coordinator.repository.getImagesDir(bundle.metadata.projectId)
            MotionEditorDialogs.showStockAssetSearchDialog(
                context = this,
                bundle = bundle,
                targetDir = imagesDir,
                scope = lifecycleScope
            ) { targetItem, localPath, attribution ->
                editorHistory.pushSnapshot(bundle, "Import Stock Asset")
                if (!bundle.attributions.any { it.assetExternalId == attribution.assetExternalId && it.provider == attribution.provider }) {
                    bundle.attributions.add(attribution)
                }
                if (targetItem != null) {
                    coordinator.assetDispatcher.bindAssetToScene(bundle, targetItem)
                } else {
                    bundle.scenes.getOrNull(selectedSceneIndex)?.mediaAssetPath = localPath
                }
                persistActiveBundle()
                bindBundleToUi(bundle)
                Toast.makeText(this, "Stock asset imported (${attribution.provider})", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnViewAttributions.setOnClickListener {
            MotionEditorDialogs.showAttributionsDialog(this, activeBundle?.attributions.orEmpty())
        }

        binding.btnGenerateVideo.setOnClickListener { triggerVideoCreation() }
        binding.fabGenerateVideo.setOnClickListener { triggerVideoCreation() }

        binding.btnAddCustomAudio.setOnClickListener {
            if (activeBundle == null) {
                Toast.makeText(this, "Generate or open a project first (or upload Source Audio in Brief)", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val roles = arrayOf(
                AudioTrackRole.VOICEOVER,
                AudioTrackRole.MUSIC,
                AudioTrackRole.SFX,
                AudioTrackRole.AMBIENT,
                AudioTrackRole.EXTRA
            )
            val labels = roles.map { it.displayName }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("Select Audio Track Role")
                .setItems(labels) { _, which ->
                    pendingCustomAudioRole = roles[which]
                    addCustomAudioLauncher.launch(arrayOf("audio/*"))
                }
                .show()
        }

        binding.btnPauseResume.setOnClickListener {
            if (binding.btnPauseResume.text.toString().equals("Pause", ignoreCase = true)) {
                coordinator.pause()
                binding.btnPauseResume.text = "Resume"
            } else {
                coordinator.resume()
                binding.btnPauseResume.text = "Pause"
            }
        }

        binding.btnStopCreation.setOnClickListener {
            coordinator.stop()
            isGeneratingNow = false
            binding.cardProgress.visibility = View.GONE
            binding.btnGenerateVideo.isEnabled = true
            binding.btnPauseResume.text = "Pause"
            clearStudioInputsAndPrepareFresh(showToast = false)
            updateFloatingGenerateButtonVisibility()
            Toast.makeText(
                this,
                "জেনারেশন বন্ধ করে সব ক্লিয়ার করা হয়েছে — নতুন ভিডিওর প্রম্পট লিখুন।",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.motionPreviewView.playbackListener = object : MotionTimelinePreviewView.PlaybackListener {
            override fun onProgress(currentMs: Long, totalMs: Long, sceneIndex: Int, isPlaying: Boolean) {
                selectedSceneIndex = sceneIndex
                binding.seekTimelineScrub.max = totalMs.toInt().coerceAtLeast(1000)
                if (!isUserScrubbing) binding.seekTimelineScrub.progress = currentMs.toInt()
                binding.multiTrackTimelineView.setPlayheadMs(currentMs)
                binding.multiTrackTimelineView.setSelected(sceneIndex, selectedLayerId)
                binding.tvPreviewTimeReadout.text = "${formatMs(currentMs)} / ${formatMs(totalMs)} • S${sceneIndex + 1}"
                binding.btnPreviewPlayPause.text = if (isPlaying) "Pause" else "Play"
            }
        }

        binding.motionPreviewView.layerTransformListener = object : MotionTimelinePreviewView.LayerTransformListener {
            override fun onLayerTransformChanged(
                sceneId: String,
                layerId: String,
                offsetX: Float,
                offsetY: Float,
                scaleX: Float,
                scaleY: Float,
                rotationDeg: Float,
                finished: Boolean
            ) {
                selectedLayerId = layerId
                if (finished) {
                    activeBundle?.let {
                        editorHistory.pushSnapshot(it, "Transform Layer")
                        persistActiveBundle()
                        refreshUndoRedoUi()
                    }
                }
            }
        }

        binding.seekTimelineScrub.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) binding.motionPreviewView.seekToMs(p.toLong())
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { isUserScrubbing = true }
            override fun onStopTrackingTouch(sb: SeekBar?) { isUserScrubbing = false }
        })

        binding.btnStepBackFrame.setOnClickListener { binding.motionPreviewView.stepFrames(-1) }
        binding.btnStepForwardFrame.setOnClickListener { binding.motionPreviewView.stepFrames(1) }

        binding.btnQuickAspectToggle.setOnClickListener {
            val bundle = activeBundle ?: return@setOnClickListener
            editorHistory.pushSnapshot(bundle, "Switch Aspect Ratio")
            bundle.metadata.aspectRatio = when (bundle.metadata.aspectRatio) {
                VideoAspectRatio.RATIO_16_9 -> VideoAspectRatio.RATIO_9_16
                VideoAspectRatio.RATIO_9_16 -> VideoAspectRatio.RATIO_1_1
                VideoAspectRatio.RATIO_1_1 -> VideoAspectRatio.RATIO_16_9
            }
            persistActiveBundle()
            bindBundleToUi(bundle)
        }

        binding.btnTimelineUndo.setOnClickListener {
            val current = activeBundle ?: return@setOnClickListener
            val (restored, label) = editorHistory.undo(current) ?: return@setOnClickListener
            activeBundle = restored
            persistActiveBundle()
            bindBundleToUi(restored)
            Toast.makeText(this, "Undid: $label", Toast.LENGTH_SHORT).show()
        }

        binding.btnTimelineRedo.setOnClickListener {
            val current = activeBundle ?: return@setOnClickListener
            val (restored, label) = editorHistory.redo(current) ?: return@setOnClickListener
            activeBundle = restored
            persistActiveBundle()
            bindBundleToUi(restored)
            Toast.makeText(this, "Redid: $label", Toast.LENGTH_SHORT).show()
        }

        binding.btnZoomInTimeline.setOnClickListener { binding.multiTrackTimelineView.zoomIn() }
        binding.btnZoomOutTimeline.setOnClickListener { binding.multiTrackTimelineView.zoomOut() }
        binding.swTimelineSnap.setOnCheckedChangeListener { _, checked ->
            binding.multiTrackTimelineView.setSnapEnabled(checked)
        }

        binding.multiTrackTimelineView.listener = object : MultiTrackTimelineView.TimelineInteractionListener {
            override fun onSeekRequested(timeMs: Long) {
                binding.motionPreviewView.seekToMs(timeMs)
            }

            override fun onClipSelected(sceneIndex: Int, layerId: String?) {
                selectedSceneIndex = sceneIndex
                selectedLayerId = layerId
                binding.motionPreviewView.setSelectedLayerId(layerId)
                binding.multiTrackTimelineView.setSelected(sceneIndex, layerId)
            }

            override fun onTrackMuteToggled(trackType: TimelineTrackType) {
                val b = activeBundle ?: return
                editorHistory.pushSnapshot(b, "Toggle Track Mute")
                val muted = EditorCommandHistory.toggleTrackMute(b, trackType)
                if (trackType in setOf(TimelineTrackType.VOICEOVER, TimelineTrackType.BACKGROUND_MUSIC, TimelineTrackType.SOUND_EFFECTS)) {
                    val role = when (trackType) {
                        TimelineTrackType.VOICEOVER -> AudioTrackRole.VOICEOVER
                        TimelineTrackType.BACKGROUND_MUSIC -> AudioTrackRole.MUSIC
                        else -> AudioTrackRole.SFX
                    }
                    b.audioTracks.filter { it.trackRole == role }.forEach { it.muted = muted }
                    lifecycleScope.launch {
                        coordinator.remixBundleAudio(b)
                        bindBundleToUi(b)
                    }
                } else {
                    persistActiveBundle()
                    bindBundleToUi(b)
                }
            }

            override fun onTrackVisibleToggled(trackType: TimelineTrackType) {
                val b = activeBundle ?: return
                editorHistory.pushSnapshot(b, "Toggle Track Visibility")
                EditorCommandHistory.toggleTrackVisible(b, trackType)
                persistActiveBundle()
                bindBundleToUi(b)
            }

            override fun onTrackLockedToggled(trackType: TimelineTrackType) {
                val b = activeBundle ?: return
                editorHistory.pushSnapshot(b, "Toggle Track Lock")
                EditorCommandHistory.toggleTrackLocked(b, trackType)
                persistActiveBundle()
                bindBundleToUi(b)
            }
        }

        binding.btnSplitScene.setOnClickListener {
            val b = activeBundle ?: return@setOnClickListener
            val playhead = binding.motionPreviewView.getCurrentTimelineMs()
            editorHistory.pushSnapshot(b, "Split Scene")
            val splitNew = EditorCommandHistory.splitSceneAtMs(b, playhead)
            if (splitNew != null) {
                persistActiveBundle()
                bindBundleToUi(b)
                Toast.makeText(this, "Split scene at ${formatMs(playhead)}", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Move playhead inside a scene (>1s from edges) to split", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnDuplicateScene.setOnClickListener {
            val b = activeBundle ?: return@setOnClickListener
            val activeScene = b.scenes.getOrNull(selectedSceneIndex) ?: return@setOnClickListener
            editorHistory.pushSnapshot(b, "Duplicate Scene")
            if (EditorCommandHistory.duplicateScene(b, activeScene.sceneId) != null) {
                persistActiveBundle()
                bindBundleToUi(b)
                Toast.makeText(this, "Duplicated ${activeScene.title}", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnAddMarker.setOnClickListener {
            val b = activeBundle ?: return@setOnClickListener
            val tMs = binding.motionPreviewView.getCurrentTimelineMs()
            val input = EditText(this).apply {
                hint = "Marker note (e.g. Beat Drop)"
            }
            AlertDialog.Builder(this)
                .setTitle("Add Timeline Marker at ${formatMs(tMs)}")
                .setView(input)
                .setPositiveButton("Add") { _, _ ->
                    editorHistory.pushSnapshot(b, "Add Marker")
                    EditorCommandHistory.addMarker(b, tMs, input.text.toString().trim())
                    persistActiveBundle()
                    bindBundleToUi(b)
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        binding.btnOpenLayerInspector.setOnClickListener {
            val b = activeBundle ?: return@setOnClickListener
            val scene = b.scenes.getOrNull(selectedSceneIndex) ?: return@setOnClickListener
            editorHistory.pushSnapshot(b, "Edit Layer & Keyframes")
            MotionEditorDialogs.showLayerInspectorDialog(this, scene, selectedLayerId) {
                persistActiveBundle()
                bindBundleToUi(b)
            }
        }

        binding.btnOpenSfxBrowser.setOnClickListener {
            val b = activeBundle ?: return@setOnClickListener
            val scene = b.scenes.getOrNull(selectedSceneIndex) ?: return@setOnClickListener
            MotionEditorDialogs.showSfxBrowserDialog(this, scene.sfxPresetId) { preset ->
                editorHistory.pushSnapshot(b, "Apply SFX Preset")
                scene.sfxPresetId = preset.id
                scene.sfxKind = preset.baseKind
                lifecycleScope.launch {
                    coordinator.remixBundleAudio(b)
                    persistActiveBundle()
                    bindBundleToUi(b)
                    Toast.makeText(this@VideoCreationStudioActivity, "Applied SFX: ${preset.name}", Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnOpenVfxBrowser.setOnClickListener {
            val b = activeBundle ?: return@setOnClickListener
            val scene = b.scenes.getOrNull(selectedSceneIndex) ?: return@setOnClickListener
            MotionEditorDialogs.showVfxBrowserDialog(this, scene.vfxPresetIds) { chosenIds ->
                editorHistory.pushSnapshot(b, "Apply VFX Presets")
                scene.vfxPresetIds = chosenIds.toMutableList()
                scene.isRendered = false
                persistActiveBundle()
                bindBundleToUi(b)
                Toast.makeText(this, "Applied ${chosenIds.size} VFX preset(s) to ${scene.title}", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnPreviewPlayPause.setOnClickListener {
            if (binding.motionPreviewView.isCurrentlyPlaying()) binding.motionPreviewView.pause()
            else binding.motionPreviewView.play()
        }
        binding.btnPreviewStop.setOnClickListener { binding.motionPreviewView.stop() }
        binding.btnPreviewSpeed.setOnClickListener {
            currentSpeedIndex = (currentSpeedIndex + 1) % playbackSpeeds.size
            val spd = playbackSpeeds[currentSpeedIndex]
            binding.motionPreviewView.setPlaybackSpeed(spd)
            binding.btnPreviewSpeed.text = "${spd}x"
        }
        binding.btnPreviewFullscreen.setOnClickListener {
            val b = activeBundle ?: return@setOnClickListener
            MotionStudioDialogs.showFullscreenPreviewDialog(
                this,
                b,
                coordinator.motionGraphicsEngine,
                binding.motionPreviewView.getCurrentTimelineMs()
            )
        }

        binding.btnExportFinalMp4.setOnClickListener { openVerifiedExportFlow() }

        binding.btnRemixMasterAudio.setOnClickListener {
            val bundle = activeBundle ?: return@setOnClickListener
            applyAudioUiToBundle(bundle)
            lifecycleScope.launch {
                coordinator.remixBundleAudio(bundle)
                binding.motionPreviewView.setBundle(bundle, coordinator.motionGraphicsEngine)
                bindBundleToUi(bundle)
                Toast.makeText(this@VideoCreationStudioActivity, "5-Track Audio Master Re-Mixed", Toast.LENGTH_SHORT).show()
            }
        }

        setupExportPlayerButtons()
    }

    private fun setupExportPlayerButtons() {
        binding.btnPlayPauseVideo.setOnClickListener {
            if (binding.videoPreview.isPlaying) {
                binding.videoPreview.pause()
                binding.btnPlayPauseVideo.setImageResource(R.drawable.ic_voice_play)
            } else {
                binding.videoPreview.start()
                binding.btnPlayPauseVideo.setImageResource(R.drawable.ic_voice_pause)
            }
        }

        binding.btnShareVideo.setOnClickListener {
            val file = activeVideoPath?.let { File(it) }
            if (file != null && file.exists()) {
                val shareTitle = activeBundle?.metadata?.title?.takeIf { it.isNotBlank() } ?: file.nameWithoutExtension
                startActivity(Intent.createChooser(coordinator.exportManager.createShareIntent(file, shareTitle), "Share Video"))
            } else {
                Toast.makeText(this, "Exported video file not found", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnOpenInGallery.setOnClickListener {
            val galleryUri = activeBundle?.metadata?.exportedGalleryUri
            val path = activeVideoPath
            val targetUri = when {
                !galleryUri.isNullOrBlank() -> Uri.parse(galleryUri)
                !path.isNullOrBlank() && File(path).exists() ->
                    FileProvider.getUriForFile(this, "$packageName.fileprovider", File(path))
                else -> null
            } ?: return@setOnClickListener

            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(targetUri, "video/mp4")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                })
            }.onFailure {
                Toast.makeText(this, "No MP4 player installed", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun triggerVideoCreation() {
        val activeProvider = coordinator.aiManager.config.primaryProvider
        if (!coordinator.aiManager.config.hasApiKey(activeProvider)) {
            Toast.makeText(
                this,
                "স্যাম্পল ভিডিও বন্ধ — আগে AI & Keys থেকে ${activeProvider.displayName} API Key যোগ করুন।",
                Toast.LENGTH_LONG
            ).show()
            selectStudioTab(4)
            showAiSetupSlide(0)
            return
        }

        val rawTopic = binding.etVideoTopic.text.toString().trim()
        val hasAudioSource = selectedSourceAudioUri != null
        val hasVideoSource = selectedSourceVideoUri != null
        if (rawTopic.isBlank() && !hasAudioSource && !hasVideoSource) {
            Toast.makeText(this, "Enter a topic, upload audio, or pick a source video", Toast.LENGTH_SHORT).show()
            return
        }
        val effectiveTopic = rawTopic.ifBlank {
            selectedSourceVideoName?.substringBeforeLast('.')?.takeIf { it.isNotBlank() }
                ?: selectedSourceAudioName?.substringBeforeLast('.')?.takeIf { it.isNotBlank() }
                ?: rawTopic
        }

        val effectiveMode = when {
            hasVideoSource && selectedInputMode == StudioInputMode.VIDEO_TO_VIDEO -> StudioInputMode.VIDEO_TO_VIDEO
            hasAudioSource && selectedInputMode == StudioInputMode.AUDIO_TO_VIDEO -> StudioInputMode.AUDIO_TO_VIDEO
            hasVideoSource -> StudioInputMode.VIDEO_TO_VIDEO
            hasAudioSource -> StudioInputMode.AUDIO_TO_VIDEO
            else -> selectedInputMode
        }

        val ratio = when (binding.chipGroupRatio.checkedChipId) {
            binding.chipRatioVertical.id -> VideoAspectRatio.RATIO_9_16
            binding.chipRatioSquare.id -> VideoAspectRatio.RATIO_1_1
            else -> VideoAspectRatio.RATIO_16_9
        }
        val platform = when (ratio) {
            VideoAspectRatio.RATIO_9_16 -> VideoPlatform.YOUTUBE_SHORTS
            VideoAspectRatio.RATIO_1_1 -> VideoPlatform.UNIVERSAL_SQUARE
            else -> VideoPlatform.YOUTUBE_LONG
        }
        val duration = when (binding.chipGroupDuration.checkedChipId) {
            binding.chipDur30.id -> 30
            binding.chipDur60.id -> 60
            binding.chipDur180.id -> 180
            else -> 90
        }
        val language = if (binding.chipGroupLanguage.checkedChipId == binding.chipLangEn.id) "en" else "bn"
        val theme = when (binding.chipGroupTheme.checkedChipId) {
            binding.chipThemeCyberpunk.id -> MotionVisualTheme.CYBERPUNK_GLOW
            binding.chipThemeAurora.id -> MotionVisualTheme.AURORA_STORY
            binding.chipThemeSunset.id -> MotionVisualTheme.SUNSET_FIRE
            else -> MotionVisualTheme.MODERN_TECH
        }
        val voiceMode = when (binding.chipGroupVoiceEngine.checkedChipId) {
            binding.chipVoiceOpenRouter.id -> VoiceEngineMode.OPENROUTER_AI_VOICE
            binding.chipVoiceSilent.id -> VoiceEngineMode.SILENT_NO_VO
            else -> VoiceEngineMode.SYSTEM_NEURAL_TTS
        }

        val request = VideoGenerationRequest(
            topic = effectiveTopic,
            rawScriptOrNotes = if (isScriptExpanded) binding.etCustomScript.text.toString().trim() else null,
            targetDurationSeconds = duration,
            language = language,
            visualTheme = theme,
            targetPlatform = platform,
            aspectRatio = ratio,
            isAppPromotionMode = binding.swAppPromoMode.isChecked,
            allowMatchingSeriesStyle = binding.swAllowMatchingStyle.isChecked,
            userUploadedAssets = preUploadedAssets.map { it.copy() },
            voiceEngineMode = voiceMode,
            sourceAudioUriString = selectedSourceAudioUri?.toString(),
            sourceAudioDisplayName = selectedSourceAudioName,
            inputMode = effectiveMode,
            sourceVideoUriString = selectedSourceVideoUri?.toString(),
            sourceVideoDisplayName = selectedSourceVideoName,
            preserveOriginalAudio = binding.swPreserveOriginalAudio.isChecked,
            preserveSourceAspectRatio = binding.swPreserveSourceAspectRatio.isChecked
        )

        isGeneratingNow = true
        binding.btnPauseResume.text = "Pause"
        binding.cardProgress.visibility = View.VISIBLE
        binding.btnGenerateVideo.isEnabled = false
        updateFloatingGenerateButtonVisibility()
        binding.studioScrollView.smoothScrollTo(0, 0)

        coordinator.startAutonomousVideoCreation(request) { result ->
            isGeneratingNow = false
            binding.btnGenerateVideo.isEnabled = true
            updateFloatingGenerateButtonVisibility()
            when (result) {
                is VideoCreationCoordinator.CoordinatorResult.Success -> {
                    bindBundleToUi(result.bundle)
                    loadRecentProjects()
                    openRouterController.refreshUsageTelemetry()
                    Toast.makeText(this, result.messageBn, Toast.LENGTH_LONG).show()
                }
                is VideoCreationCoordinator.CoordinatorResult.NeedsAssets -> {
                    bindBundleToUi(result.bundle)
                    selectStudioTab(2)
                    Toast.makeText(this, result.messageBn, Toast.LENGTH_LONG).show()
                }
                is VideoCreationCoordinator.CoordinatorResult.Error -> {
                    binding.cardProgress.visibility = View.GONE
                    openRouterController.refreshUsageTelemetry()
                    showSavedErrorBanner(result.errorRecord, result.messageBn)
                    Toast.makeText(this, "${result.messageBn} (Saved in Errors)", Toast.LENGTH_LONG).show()
                    if (result.requiresOpenRouterSetup) selectStudioTab(4)
                }
            }
        }
    }

    private fun openVerifiedExportFlow() {
        val bundle = activeBundle ?: run {
            Toast.makeText(this, "Generate or load a project first", Toast.LENGTH_SHORT).show()
            return
        }
        val caps = coordinator.renderEngine.getSupportedCapabilities()
        MotionStudioDialogs.showVerifiedExportDialog(
            this,
            caps,
            bundle.metadata.resolutionPreset,
            bundle.metadata.frameRate
        ) { preset, fps, dest ->
            binding.motionPreviewView.pause()
            isGeneratingNow = true
            binding.cardProgress.visibility = View.VISIBLE
            updateFloatingGenerateButtonVisibility()
            coordinator.exportFinalVideo(bundle, preset, fps, dest) { result ->
                isGeneratingNow = false
                updateFloatingGenerateButtonVisibility()
                when (result) {
                    is VideoCreationCoordinator.CoordinatorResult.Success -> {
                        bindBundleToUi(result.bundle)
                        loadRecentProjects()
                        selectStudioTab(0)
                        Toast.makeText(this, result.messageBn, Toast.LENGTH_LONG).show()
                    }
                    is VideoCreationCoordinator.CoordinatorResult.NeedsAssets -> {
                        binding.cardProgress.visibility = View.GONE
                        selectStudioTab(2)
                        Toast.makeText(this, result.messageBn, Toast.LENGTH_LONG).show()
                    }
                    is VideoCreationCoordinator.CoordinatorResult.Error -> {
                        binding.cardProgress.visibility = View.GONE
                        showSavedErrorBanner(result.errorRecord, result.messageBn)
                        Toast.makeText(this, "${result.messageBn} (Saved in Errors)", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun observeFlows() {
        lifecycleScope.launch {
            coordinator.progressManager.progressFlow.collectLatest { state ->
                if (state.projectId.isBlank() && state.stage == PipelineStage.INIT && state.percentage == 0) {
                    binding.cardProgress.visibility = View.GONE
                    binding.btnPauseResume.text = "Pause"
                } else if (state.percentage > 0 || state.stage != PipelineStage.INIT) {
                    binding.cardProgress.visibility = View.VISIBLE
                    binding.tvProgressStageTitle.text = state.stage.titleBn
                    binding.tvProgressPercent.text = "${state.percentage}%"
                    binding.progressBar.progress = state.percentage
                    binding.tvBengaliNarration.text = state.messageBn
                    binding.btnPauseResume.text = if (state.isPaused) "Resume" else "Pause"
                    if (state.isCompleted || state.isFailed) {
                        isGeneratingNow = false
                        binding.cardProgress.visibility = View.GONE
                        binding.btnGenerateVideo.isEnabled = true
                        binding.btnPauseResume.text = "Pause"
                        updateFloatingGenerateButtonVisibility()
                    }
                }
            }
        }
        lifecycleScope.launch {
            coordinator.activeBundleFlow.collectLatest { bundle ->
                if (bundle != null) bindBundleToUi(bundle)
            }
        }
        lifecycleScope.launch {
            coordinator.errorRepository.errorsFlow.collectLatest { errors ->
                val unresolved = errors.count { !it.isResolved }
                binding.btnErrorHistory.text = if (errors.isEmpty()) "Errors" else "Errors (${errors.size})"
                val latestUnresolved = errors.firstOrNull { !it.isResolved && !it.isWarningFallback }
                if (unresolved > 0 && latestUnresolved != null && !isGeneratingNow) {
                    showSavedErrorBanner(latestUnresolved, latestUnresolved.userMessageBn)
                } else if (unresolved == 0) {
                    binding.cardErrorSavedBanner.visibility = View.GONE
                }
            }
        }
    }

    private fun openErrorHistoryModal() {
        val errors = coordinator.errorRepository.errorsFlow.value
        MotionStudioDialogs.showErrorHistoryModal(
            context = this,
            errors = errors,
            onCopyReport = { rec ->
                val report = coordinator.errorRepository.formatDiagnosticReport(rec)
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("JARVIS Video Error Report", report))
                Toast.makeText(this, "Error diagnostics copied! Paste anytime.", Toast.LENGTH_SHORT).show()
            },
            onFixWithJarvis = { rec -> runAutoRepairAndRetry(rec) },
            onClearAll = {
                coordinator.errorRepository.clearAll()
                binding.cardErrorSavedBanner.visibility = View.GONE
                Toast.makeText(this, "Cleared error history", Toast.LENGTH_SHORT).show()
            }
        )
    }

    private fun runAutoRepairAndRetry(record: VideoErrorRecord) {
        isGeneratingNow = true
        binding.btnPauseResume.text = "Pause"
        binding.cardErrorSavedBanner.visibility = View.GONE
        binding.cardProgress.visibility = View.VISIBLE
        binding.btnGenerateVideo.isEnabled = false
        updateFloatingGenerateButtonVisibility()
        binding.studioScrollView.smoothScrollTo(0, 0)

        val repair = coordinator.retryWithAutoRepair(record, preUploadedAssets.map { it.copy() }) { result, applied ->
            isGeneratingNow = false
            binding.btnGenerateVideo.isEnabled = true
            updateFloatingGenerateButtonVisibility()
            when (result) {
                is VideoCreationCoordinator.CoordinatorResult.Success -> {
                    bindBundleToUi(result.bundle)
                    loadRecentProjects()
                    openRouterController.refreshUsageTelemetry()
                    refreshHeaderAndBanner()
                    Toast.makeText(this, "Fixed & Created! ${applied.summaryBn}", Toast.LENGTH_LONG).show()
                }
                is VideoCreationCoordinator.CoordinatorResult.NeedsAssets -> {
                    bindBundleToUi(result.bundle)
                    selectStudioTab(2)
                    Toast.makeText(this, result.messageBn, Toast.LENGTH_LONG).show()
                }
                is VideoCreationCoordinator.CoordinatorResult.Error -> {
                    binding.cardProgress.visibility = View.GONE
                    openRouterController.refreshUsageTelemetry()
                    showSavedErrorBanner(result.errorRecord, result.messageBn)
                    Toast.makeText(this, result.messageBn, Toast.LENGTH_LONG).show()
                }
            }
        }
        Toast.makeText(this, "Jarvis Auto-Fix: ${repair.summaryBn}", Toast.LENGTH_LONG).show()
    }

    private fun showSavedErrorBanner(record: VideoErrorRecord?, fallbackMsg: String) {
        val summary = record?.let {
            "Saved Error (${it.stageName} ${it.progressPercent}%): ${it.userMessageBn}"
        } ?: fallbackMsg
        binding.tvErrorBannerSummary.text = summary
        binding.cardErrorSavedBanner.visibility = View.VISIBLE
    }

    private fun bindBundleToUi(bundle: MotionProjectBundle) {
        activeBundle = bundle
        binding.tvPreviewProjectTitle.text = "${bundle.metadata.title} (${bundle.metadata.aspectRatio.ratioString})"
        binding.btnQuickAspectToggle.text = bundle.metadata.aspectRatio.ratioString
        binding.motionPreviewView.setBundle(bundle, coordinator.motionGraphicsEngine)
        binding.multiTrackTimelineView.setBundle(bundle)
        binding.multiTrackTimelineView.setSelected(selectedSceneIndex, selectedLayerId)
        refreshUndoRedoUi()
        sceneAdapter.submitList(bundle.scenes)
        assetAdapter.submitList(bundle.assetManifest)
        audioTracksAdapter.submitList(bundle.audioTracks)

        val readyCount = bundle.assetManifest.count { it.status == AssetStatus.READY }
        binding.tvAssetCenterSummary.text = "$readyCount/${bundle.assetManifest.size} Assets Ready • Attributions: ${bundle.attributions.size} • App Promo: ${if (bundle.creativeDirection.isAppPromotionMode) "Protected Real Media" else "Dynamic Production"}"

        val genreIdx = MusicGenre.entries.indexOf(bundle.creativeDirection.musicGenre).coerceAtLeast(0)
        if (binding.spMusicGenre.selectedItemPosition != genreIdx) binding.spMusicGenre.setSelection(genreIdx)
        binding.seekVoVolume.progress = ((bundle.audioTracks.firstOrNull { it.trackRole == AudioTrackRole.VOICEOVER }?.volume ?: 1.05f) * 100).toInt()
        binding.seekMusicVolume.progress = ((bundle.audioTracks.firstOrNull { it.trackRole == AudioTrackRole.MUSIC }?.volume ?: 0.56f) * 100).toInt()
        binding.seekSfxVolume.progress = ((bundle.audioTracks.firstOrNull { it.trackRole == AudioTrackRole.SFX }?.volume ?: 0.65f) * 100).toInt()
        binding.seekAmbientVolume.progress = ((bundle.audioTracks.firstOrNull { it.trackRole == AudioTrackRole.AMBIENT }?.volume ?: 0.18f) * 100).toInt()

        val exportedPath = bundle.metadata.exportedVideoPath
        activeVideoPath = exportedPath
        if (!exportedPath.isNullOrBlank() && File(exportedPath).exists()) {
            binding.cardResultPlayer.visibility = View.VISIBLE
            binding.tvCompletedTitle.text = bundle.metadata.title
            binding.tvVideoSpecsBadge.text = "${bundle.metadata.resolutionPreset.label} • ${bundle.metadata.durationFormatted ?: ""}"
            binding.videoPreview.setVideoPath(exportedPath)
            binding.videoPreview.setOnPreparedListener { mp -> mp.isLooping = true }
            bundle.metadata.qaReport?.let { qa ->
                binding.tvQaStatus.text = "✓ ${qa.width}x${qa.height} @ ${qa.measuredFps}fps • ${qa.fileSizeFormatted} • Frames: ${qa.encodedFrameCount}/${qa.expectedFrameCount} • Gap: ${qa.timelineGapMs}ms"
            }
        }
    }

    private fun applyAudioUiToBundle(bundle: MotionProjectBundle) {
        val voVol = binding.seekVoVolume.progress / 100f
        val musVol = binding.seekMusicVolume.progress / 100f
        val sfxVol = binding.seekSfxVolume.progress / 100f
        val ambVol = binding.seekAmbientVolume.progress / 100f
        val duck = binding.swVoiceDucking.isChecked

        for (clip in bundle.audioTracks) {
            when (clip.trackRole) {
                AudioTrackRole.VOICEOVER -> clip.volume = voVol
                AudioTrackRole.MUSIC -> {
                    clip.volume = musVol
                    clip.duckUnderVoiceover = duck
                }
                AudioTrackRole.SFX -> clip.volume = sfxVol
                AudioTrackRole.AMBIENT -> {
                    clip.volume = ambVol
                    clip.duckUnderVoiceover = duck
                }
                AudioTrackRole.EXTRA -> {}
            }
        }
    }

    private fun refreshPreUploadsUi() {
        binding.rvPreUploadedAssets.visibility = if (preUploadedAssets.isEmpty()) View.GONE else View.VISIBLE
        preUploadAdapter.submitList(preUploadedAssets)
        refreshPreUploadsSummary()
    }

    private fun refreshPreUploadsSummary() {
        val selected = preUploadedAssets.count { it.isSelected }
        binding.tvPreUploadSummary.text = if (preUploadedAssets.isEmpty()) {
            "Select as many images as you want to weave into scenes"
        } else {
            "$selected/${preUploadedAssets.size} image(s) active — tap a label to describe its scene"
        }
    }

    private fun refreshSourceAudioUi() {
        if (selectedSourceAudioUri != null) {
            binding.tvSourceAudioName.text = "Source Track: ${selectedSourceAudioName ?: "Audio Selected"} • Ready to Generate"
            binding.btnClearSourceAudio.visibility = View.VISIBLE
        } else {
            binding.tvSourceAudioName.text = "Optional: Upload audio and tap Generate — scenes auto-sync even without a prompt"
            binding.btnClearSourceAudio.visibility = View.GONE
        }
    }

    private fun refreshSourceVideoUi() {
        if (selectedSourceVideoUri != null) {
            binding.tvSourceVideoName.text = "Source Video: ${selectedSourceVideoName ?: "Clip Selected"} • Ready for Video-to-Video"
            binding.btnClearSourceVideo.visibility = View.VISIBLE
        } else {
            binding.tvSourceVideoName.text = "Optional: Pick an existing MP4 to add AI motion graphics, VFX, captions & SFX"
            binding.btnClearSourceVideo.visibility = View.GONE
        }
    }

    private fun refreshUndoRedoUi() {
        binding.btnTimelineUndo.isEnabled = editorHistory.canUndo()
        binding.btnTimelineRedo.isEnabled = editorHistory.canRedo()
    }

    private fun promptEditPreUploadLabel(asset: PreUploadedAsset) {
        val input = EditText(this).apply {
            setText(asset.label.ifBlank { asset.displayName })
            hint = "Describe what this image shows"
        }
        AlertDialog.Builder(this)
            .setTitle("Image Scene Label")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                asset.label = input.text.toString().trim()
                preUploadAdapter.notifyDataSetChanged()
                refreshPreUploadsSummary()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun togglePreviewClipAudio(clip: AudioTrackClip) {
        if (playingClipId == clip.clipId) {
            stopClipAudioPreview()
            return
        }
        stopClipAudioPreview()
        val path = clip.filePath ?: return
        val file = File(path)
        if (!file.exists()) {
            Toast.makeText(this, "Audio clip file not generated yet", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            previewAudioPlayer = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                setOnCompletionListener { stopClipAudioPreview() }
                prepare()
                start()
            }
            playingClipId = clip.clipId
            audioTracksAdapter.notifyDataSetChanged()
        } catch (e: Exception) {
            stopClipAudioPreview()
            Toast.makeText(this, "Cannot preview clip: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopClipAudioPreview() {
        runCatching { previewAudioPlayer?.stop() }
        runCatching { previewAudioPlayer?.release() }
        previewAudioPlayer = null
        playingClipId = null
        audioTracksAdapter.notifyDataSetChanged()
    }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
            }
        }.getOrNull()
    }

    private suspend fun decodeSampledBitmap(uri: Uri, reqW: Int, reqH: Int): Bitmap? = withContext(Dispatchers.IO) {
        runCatching {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return@withContext null
            var inSample = 1
            while ((opts.outWidth / inSample) > reqW * 2 && (opts.outHeight / inSample) > reqH * 2) {
                inSample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = inSample }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
        }.getOrNull()
    }

    private fun openSceneEditor(scene: StoryboardScene) {
        val bundle = activeBundle ?: return
        MotionStudioDialogs.showSceneEditorDialog(
            context = this,
            scene = scene,
            canDelete = bundle.scenes.size > 1,
            onSave = { persistActiveBundle() },
            onDuplicate = { src ->
                val copy = src.copy(
                    sceneId = "scene_${System.currentTimeMillis().toString().takeLast(4)}",
                    title = "${src.title} (Copy)",
                    layers = src.layers.map { it.copy(layerId = "${it.layerId}_copy") }.toMutableList()
                )
                bundle.scenes.add(copy)
                persistActiveBundle()
            },
            onDelete = { target ->
                bundle.scenes.removeAll { it.sceneId == target.sceneId }
                persistActiveBundle()
            }
        )
    }

    private fun swapScenes(fromIdx: Int, toIdx: Int) {
        val bundle = activeBundle ?: return
        if (fromIdx !in bundle.scenes.indices || toIdx !in bundle.scenes.indices) return
        Collections.swap(bundle.scenes, fromIdx, toIdx)
        persistActiveBundle()
    }

    private fun handlePickedMediaUri(assetId: String, uri: Uri, confirmOverwrite: Boolean) {
        val bundle = activeBundle ?: return
        lifecycleScope.launch {
            val dir = coordinator.repository.getAssetsDir(bundle.metadata.projectId)
            val res = coordinator.assetDispatcher.importAssetFromUri(bundle, assetId, uri, dir, confirmOverwrite)
            if (res.needsOverwriteConfirmation) {
                MotionStudioDialogs.showApprovedOverwriteDialog(this@VideoCreationStudioActivity, res.updatedItem?.title ?: assetId) {
                    handlePickedMediaUri(assetId, uri, confirmOverwrite = true)
                }
            } else if (res.success) {
                persistActiveBundle()
                Toast.makeText(this@VideoCreationStudioActivity, "Asset imported & hot-swapped into timeline", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this@VideoCreationStudioActivity, res.errorMessage ?: "Import failed", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun handleRegenerateAsset(item: AssetManifestItem, confirmOverwrite: Boolean) {
        val bundle = activeBundle ?: return
        lifecycleScope.launch {
            val imagesDir = coordinator.repository.getImagesDir(bundle.metadata.projectId)
            val res = coordinator.assetDispatcher.regenerateAsset(bundle, item.assetId, imagesDir, confirmOverwrite)
            if (res.needsOverwriteConfirmation) {
                MotionStudioDialogs.showApprovedOverwriteDialog(this@VideoCreationStudioActivity, item.title) {
                    handleRegenerateAsset(item, confirmOverwrite = true)
                }
            } else if (res.success) {
                persistActiveBundle()
            } else {
                Toast.makeText(this@VideoCreationStudioActivity, res.errorMessage ?: "Regenerate failed", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun persistActiveBundle() {
        val bundle = activeBundle ?: return
        lifecycleScope.launch {
            coordinator.updateAndPersistBundle(bundle)
        }
    }

    private fun clearStudioInputsAndPrepareFresh(showToast: Boolean) {
        stopClipAudioPreview()
        binding.motionPreviewView.stop()
        runCatching { binding.videoPreview.stopPlayback() }
        coordinator.clearActiveSession()

        activeBundle = null
        activeVideoPath = null
        selectedSceneIndex = 0
        selectedLayerId = null
        editorHistory.clear()
        refreshUndoRedoUi()

        binding.etVideoTopic.setText("")
        binding.etCustomScript.setText("")
        isScriptExpanded = false
        binding.etCustomScript.visibility = View.GONE
        binding.ivScriptExpandIcon.rotation = 0f

        selectedSourceAudioUri = null
        selectedSourceAudioName = null
        selectedSourceVideoUri = null
        selectedSourceVideoName = null
        preUploadedAssets.clear()
        selectedInputMode = StudioInputMode.TEXT_TO_VIDEO
        binding.chipModeTextToVideo.isChecked = true
        refreshSourceAudioUi()
        refreshSourceVideoUi()
        refreshPreUploadsUi()

        sceneAdapter.submitList(emptyList())
        assetAdapter.submitList(emptyList())
        audioTracksAdapter.submitList(emptyList())
        binding.tvAssetCenterSummary.text = "Ready for a new video project"
        binding.tvPreviewProjectTitle.text = "New Motion Project"
        binding.cardResultPlayer.visibility = View.GONE
        binding.cardErrorSavedBanner.visibility = View.GONE
        binding.cardProgress.visibility = View.GONE
        binding.btnPauseResume.text = "Pause"
        binding.btnGenerateVideo.isEnabled = true

        selectStudioTab(0)
        updateFloatingGenerateButtonVisibility(0)
        binding.etVideoTopic.requestFocus()
        if (showToast) {
            Toast.makeText(this, "সব প্রম্পট ও ডাটা ক্লিয়ার হয়েছে — নতুন ভিডিও শুরু করুন", Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshHeaderAndBanner() {
        val cfg = coordinator.aiManager.config
        val provider = cfg.primaryProvider
        val hasKey = cfg.hasApiKey(provider)
        binding.cardOpenRouterBanner.visibility = if (hasKey) View.GONE else View.VISIBLE
        if (!hasKey) {
            binding.tvBannerOrPrompt.text =
                "Configure a ${provider.displayName} API Key in AI & Keys (or switch Operator)."
        }
        val modelShort = cfg.getSelectedModelId(provider).substringAfterLast('/')
        val keyCount = cfg.getKeys(provider).size
        binding.tvStudioModelBadge.text = if (hasKey) {
            "${provider.shortLabel} ($keyCount): $modelShort • Ready"
        } else {
            "${provider.shortLabel} Key Needed • AI & Keys"
        }
    }

    private fun loadRecentProjects() {
        lifecycleScope.launch {
            recentProjectsAdapter.submitList(coordinator.getRecentProjects())
        }
    }

    private fun applyLaunchIntent() {
        val topic = intent.getStringExtra(EXTRA_TOPIC)
        val script = intent.getStringExtra(EXTRA_SCRIPT)
        val dur = intent.getIntExtra(EXTRA_DURATION, 90)
        val lang = intent.getStringExtra(EXTRA_LANG) ?: "bn"
        val autoRun = intent.getBooleanExtra(EXTRA_AUTO_RUN, false)

        if (!topic.isNullOrBlank()) binding.etVideoTopic.setText(topic)
        if (!script.isNullOrBlank()) {
            isScriptExpanded = true
            binding.etCustomScript.visibility = View.VISIBLE
            binding.etCustomScript.setText(script)
            binding.ivScriptExpandIcon.rotation = 90f
        }
        when (dur) {
            30 -> binding.chipDur30.isChecked = true
            60 -> binding.chipDur60.isChecked = true
            180 -> binding.chipDur180.isChecked = true
            else -> binding.chipDur90.isChecked = true
        }
        if (lang.equals("en", ignoreCase = true)) binding.chipLangEn.isChecked = true else binding.chipLangBn.isChecked = true
        if (autoRun && !topic.isNullOrBlank()) triggerVideoCreation()
    }

    private fun formatMs(ms: Long): String {
        val sec = (ms / 1000L).coerceAtLeast(0L)
        return "%02d:%02d".format(sec / 60L, sec % 60L)
    }

    private inner class PreUploadAssetsAdapter(
        private val onEditLabel: (PreUploadedAsset) -> Unit,
        private val onToggleInclude: (PreUploadedAsset, Boolean) -> Unit,
        private val onRemove: (PreUploadedAsset) -> Unit,
        private val decodeThumbnail: suspend (String) -> Bitmap?
    ) : RecyclerView.Adapter<PreUploadAssetsAdapter.Holder>() {
        private var items = listOf<PreUploadedAsset>()
        fun submitList(list: List<PreUploadedAsset>) {
            items = list.toList()
            notifyDataSetChanged()
        }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(ItemPreUploadImageBinding.inflate(LayoutInflater.from(parent.context), parent, false))
        override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position])
        override fun getItemCount() = items.size
        inner class Holder(private val b: ItemPreUploadImageBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(asset: PreUploadedAsset) {
                b.tvPreUploadLabel.text = asset.label.ifBlank { asset.displayName }
                b.tvPreUploadLabel.setOnClickListener { onEditLabel(asset) }
                b.cbIncludePreUpload.setOnCheckedChangeListener(null)
                b.cbIncludePreUpload.isChecked = asset.isSelected
                b.cbIncludePreUpload.setOnCheckedChangeListener { _, isChecked -> onToggleInclude(asset, isChecked) }
                b.btnRemovePreUpload.setOnClickListener { onRemove(asset) }
                b.ivPreUploadThumb.setImageBitmap(null)
                val uriTag = asset.uriString
                b.ivPreUploadThumb.tag = uriTag
                lifecycleScope.launch {
                    val bmp = decodeThumbnail(uriTag)
                    if (b.ivPreUploadThumb.tag == uriTag && bmp != null) {
                        b.ivPreUploadThumb.setImageBitmap(bmp)
                    }
                }
            }
        }
    }

    private class RecentProjectsAdapter(
        private val onClick: (VideoProjectMetadata) -> Unit
    ) : RecyclerView.Adapter<RecentProjectsAdapter.Holder>() {
        private var items = listOf<VideoProjectMetadata>()
        fun submitList(list: List<VideoProjectMetadata>) {
            items = list
            notifyDataSetChanged()
        }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(ItemVideoProjectBinding.inflate(LayoutInflater.from(parent.context), parent, false))
        override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position])
        override fun getItemCount() = items.size
        inner class Holder(private val b: ItemVideoProjectBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(item: VideoProjectMetadata) {
                b.tvProjectTitle.text = item.title
                b.tvProjectSubtitle.text = "${item.aspectRatio.ratioString} • ${item.durationFormatted ?: "Draft"} • ${item.status}"
                b.root.setOnClickListener { onClick(item) }
            }
        }
    }

    private class SceneTimelineAdapter(
        private val onMoveUp: (Int) -> Unit,
        private val onMoveDown: (Int) -> Unit,
        private val onPreviewJump: (StoryboardScene) -> Unit,
        private val onEdit: (StoryboardScene) -> Unit
    ) : RecyclerView.Adapter<SceneTimelineAdapter.Holder>() {
        private var items = listOf<StoryboardScene>()
        fun submitList(list: List<StoryboardScene>) {
            items = list.toList()
            notifyDataSetChanged()
        }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(ItemMotionSceneBinding.inflate(LayoutInflater.from(parent.context), parent, false))
        override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position], position)
        override fun getItemCount() = items.size
        inner class Holder(private val b: ItemMotionSceneBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(scene: StoryboardScene, pos: Int) {
                b.tvSceneBadge.text = "SCENE ${pos + 1} • ${scene.sectionType}"
                b.tvSceneTitle.text = scene.title
                b.tvSceneTiming.text = "${scene.durationMs / 1000}s"
                b.tvSceneMeta.text = "Cam: ${scene.cameraMotion.name} • Trans: ${scene.transitionSpec.type.displayName} • ${scene.particlePreset.displayName}"
                b.tvSceneNarration.text = scene.voiceoverText
                b.btnSceneMoveUp.isEnabled = pos > 0
                b.btnSceneMoveDown.isEnabled = pos < items.lastIndex
                b.btnSceneMoveUp.setOnClickListener { onMoveUp(pos) }
                b.btnSceneMoveDown.setOnClickListener { onMoveDown(pos) }
                b.btnSceneJump.setOnClickListener { onPreviewJump(scene) }
                b.btnSceneEdit.setOnClickListener { onEdit(scene) }
            }
        }
    }

    private class AssetManifestAdapter(
        private val onCopyPrompt: (AssetManifestItem) -> Unit,
        private val onToggleRequired: (AssetManifestItem) -> Unit,
        private val onRegenerate: (AssetManifestItem) -> Unit,
        private val onImportClick: (AssetManifestItem) -> Unit
    ) : RecyclerView.Adapter<AssetManifestAdapter.Holder>() {
        private var items = listOf<AssetManifestItem>()
        fun submitList(list: List<AssetManifestItem>) {
            items = list.toList()
            notifyDataSetChanged()
        }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(ItemAssetManifestBinding.inflate(LayoutInflater.from(parent.context), parent, false))
        override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position])
        override fun getItemCount() = items.size
        inner class Holder(private val b: ItemAssetManifestBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(item: AssetManifestItem) {
                b.tvAssetTitle.text = item.title
                b.tvAssetStatusBadge.text = item.status.displayName
                b.tvAssetMeta.text = "${item.category.displayName} • ${item.targetResolution} • ${if (item.isRequired) "Required" else "Optional"}"
                b.tvAssetPrompt.text = item.prompt
                b.btnAssetToggleRequired.text = if (item.isRequired) "Required: On" else "Required: Off"
                b.btnAssetCopyPrompt.setOnClickListener { onCopyPrompt(item) }
                b.btnAssetToggleRequired.setOnClickListener { onToggleRequired(item) }
                b.btnAssetRegenerate.setOnClickListener { onRegenerate(item) }
                b.btnAssetImport.setOnClickListener { onImportClick(item) }
            }
        }
    }

    private class AudioTracksAdapter(
        private val onPlayToggle: (AudioTrackClip) -> Unit,
        private val onMuteToggle: (AudioTrackClip) -> Unit,
        private val onReplace: (AudioTrackClip) -> Unit,
        private val onDelete: (AudioTrackClip) -> Unit,
        private val isClipPlaying: (String) -> Boolean
    ) : RecyclerView.Adapter<AudioTracksAdapter.Holder>() {
        private var items = listOf<AudioTrackClip>()
        fun submitList(list: List<AudioTrackClip>) {
            items = list.toList()
            notifyDataSetChanged()
        }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(ItemAudioClipBinding.inflate(LayoutInflater.from(parent.context), parent, false))
        override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position])
        override fun getItemCount() = items.size
        inner class Holder(private val b: ItemAudioClipBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(clip: AudioTrackClip) {
                b.tvAudioClipRole.text = clip.trackRole.displayName.uppercase()
                b.tvAudioClipTitle.text = clip.label
                val startSec = clip.startMs / 1000L
                val durSec = clip.durationMs / 1000.0
                b.tvAudioClipTiming.text = String.format("%02d:%02d • %.1fs", startSec / 60L, startSec % 60L, durSec)
                b.btnAudioPreview.text = if (isClipPlaying(clip.clipId)) "Stop" else "Play"
                b.btnAudioMute.text = if (clip.muted) "Unmute" else "Mute"
                b.btnAudioPreview.setOnClickListener { onPlayToggle(clip) }
                b.btnAudioMute.setOnClickListener { onMuteToggle(clip) }
                b.btnAudioReplace.setOnClickListener { onReplace(clip) }
                b.btnAudioDelete.setOnClickListener { onDelete(clip) }
            }
        }
    }
}
