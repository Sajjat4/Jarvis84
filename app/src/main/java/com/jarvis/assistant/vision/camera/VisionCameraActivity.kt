package com.jarvis.assistant.vision.camera

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.camera.core.Camera
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MenuBook
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.data.preferences.GeminiApiKeyManager
import com.jarvis.assistant.data.preferences.GeminiKeyStatus
import com.jarvis.assistant.teaching.TeachingOverlayCoordinator
import com.jarvis.assistant.teaching.TeachingVisionViewModel
import com.jarvis.assistant.ui.theme.AppleGlassCircleButtonSurface
import com.jarvis.assistant.ui.theme.AppleGlassPillSurface
import com.jarvis.assistant.ui.theme.JarvisComposeTheme
import com.jarvis.assistant.ui.theme.LocalJarvisGlass
import com.jarvis.assistant.util.PermissionHelper
import com.jarvis.vision.HighlightOverlay
import com.jarvis.vision.VisionCameraLayer
import com.jarvis.vision.VisionEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Vision Camera host Activity (CameraX VisionCameraLayer + HighlightOverlay + Compose Overlay).
 */
class VisionCameraActivity : ComponentActivity() {

    companion object {
        private const val TAG = "VisionCameraActivity"
        const val EXTRA_FOCUS_HINT = "extra_focus_hint"

        fun start(context: Context, focusHint: String = "") {
            val intent = Intent(context, VisionCameraActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                if (focusHint.isNotBlank()) putExtra(EXTRA_FOCUS_HINT, focusHint)
            }
            runCatching { context.startActivity(intent) }
                .onFailure {
                    Log.w(TAG, "Unable to launch VisionCameraActivity: ${it.message}")
                    VisionCameraCoordinator.reportErrorBn("ভিশন ক্যামেরা চালু করা যায়নি। অনুগ্রহ করে আবার চেষ্টা করুন।")
                }
        }
    }

    private val viewModel: TeachingVisionViewModel by viewModels()
    private val focusHintState = mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        VisionCameraCoordinator.setCameraOpen(true)
        VisionCameraCoordinator.onCloseRequested = {
            runOnUiThread { finish() }
        }

        focusHintState.value = intent?.getStringExtra(EXTRA_FOCUS_HINT).orEmpty()

        setContent {
            JarvisComposeTheme(context = this) {
                VisionCameraHostContent(
                    viewModel = viewModel,
                    focusHint = focusHintState.value,
                    onClose = { finish() }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val newHint = intent.getStringExtra(EXTRA_FOCUS_HINT).orEmpty()
        if (newHint.isNotBlank()) {
            focusHintState.value = newHint
        }
    }

    override fun onDestroy() {
        VisionCameraCoordinator.onCloseRequested = null
        VisionCameraCoordinator.onCaptureRequested = null
        VisionCameraCoordinator.onLocateRequested = null
        VisionCameraCoordinator.onClearEngineRequested = null
        VisionCameraCoordinator.setCameraOpen(false)
        super.onDestroy()
    }
}

@Composable
private fun VisionCameraHostContent(
    viewModel: TeachingVisionViewModel,
    focusHint: String,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val glass = LocalJarvisGlass.current
    val haptic = LocalHapticFeedback.current

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var permissionRequestedOnce by remember { mutableStateOf(false) }
    var isPermanentlyDenied by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        permissionRequestedOnce = true
        hasCameraPermission = granted
        if (!granted) {
            val activity = context as? Activity
            val canAskAgain = activity != null &&
                ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.CAMERA)
            isPermanentlyDenied = !canAskAgain
        } else {
            isPermanentlyDenied = false
            VisionCameraCoordinator.clearError()
        }
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    val engine = remember {
        VisionEngine(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            apiKeys = {
                runCatching {
                    val prefs = JarvisApp.instance.preferences
                    val pool = GeminiApiKeyManager.getPool(prefs)
                    buildList {
                        val active = pool.getActiveKey().trim()
                        if (active.isNotEmpty()) add(active)
                        pool.getKeys()
                            .filter { it.status != GeminiKeyStatus.INVALID }
                            .forEach { entry ->
                                val k = entry.key.trim()
                                if (k.isNotEmpty() && k !in this) add(k)
                            }
                        val fallback = prefs.apiKey.trim()
                        if (fallback.isNotEmpty() && fallback !in this) add(fallback)
                    }
                }.getOrDefault(emptyList())
            },
            modelName = { "gemini-2.5-flash" }
        )
    }

    var useFrontCamera by remember { mutableStateOf(false) }
    var flashEnabled by remember { mutableStateOf(false) }
    var boundCamera by remember { mutableStateOf<Camera?>(null) }

    val uiState by viewModel.uiState.collectAsState()
    val previewMetrics by VisionCameraCoordinator.previewMetrics.collectAsState()
    val isBookContinuous by VisionCameraCoordinator.isBookContinuous.collectAsState()

    LaunchedEffect(focusHint) {
        if (focusHint.isNotBlank()) {
            VisionCameraCoordinator.setFocusHint(focusHint)
            engine.requestLocate(focusHint)
        }
    }

    val triggerCapture: () -> Unit = {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        val locateTarget = focusHint.ifBlank {
            VisionCameraCoordinator.activeFocusHint.value.ifBlank { "all prominent objects in view" }
        }
        engine.requestLocate(locateTarget)
    }

    DisposableEffect(engine) {
        VisionCameraCoordinator.onCaptureRequested = triggerCapture
        VisionCameraCoordinator.onLocateRequested = { query ->
            engine.requestLocate(query)
        }
        VisionCameraCoordinator.onClearEngineRequested = {
            engine.clear()
        }
        onDispose {
            VisionCameraCoordinator.onCaptureRequested = null
            VisionCameraCoordinator.onLocateRequested = null
            VisionCameraCoordinator.onClearEngineRequested = null
            engine.shutdown()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onSizeChanged { size ->
                val cur = VisionCameraCoordinator.previewMetrics.value
                VisionCameraCoordinator.updatePreviewMetrics(
                    cur.copy(
                        previewWidthPx = size.width.toFloat(),
                        previewHeightPx = size.height.toFloat(),
                        density = density.density,
                        isFrontCamera = useFrontCamera
                    )
                )
            }
    ) {
        if (hasCameraPermission) {
            VisionCameraLayer(
                engine = engine,
                useFront = useFrontCamera,
                onCamera = { boundCamera = it },
                modifier = Modifier.fillMaxSize()
            )
            HighlightOverlay(
                engine = engine,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                AppleGlassPillSurface(
                    modifier = Modifier.widthIn(max = 440.dp),
                    cornerRadius = 26.dp,
                    tonal = true
                ) {
                    Column(
                        modifier = Modifier.padding(22.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Text(
                            text = stringResource(
                                if (permissionRequestedOnce && isPermanentlyDenied) {
                                    R.string.perm_camera_denied_fallback_bn
                                } else {
                                    R.string.perm_camera_rationale_bn
                                }
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = glass.primaryInk,
                            textAlign = TextAlign.Center
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            AppleGlassCircleButtonSurface(
                                modifier = Modifier.size(52.dp),
                                activeTint = glass.accentCyan
                            ) {
                                IconButton(
                                    onClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        if (permissionRequestedOnce && isPermanentlyDenied) {
                                            PermissionHelper.openAppSettings(context)
                                        } else {
                                            permissionLauncher.launch(Manifest.permission.CAMERA)
                                        }
                                    },
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .minimumInteractiveComponentSize()
                                        .testTag("vision_grant_camera_btn")
                                ) {
                                    Icon(
                                        imageVector = if (permissionRequestedOnce && isPermanentlyDenied) {
                                            Icons.Rounded.Settings
                                        } else {
                                            Icons.Rounded.PhotoCamera
                                        },
                                        contentDescription = stringResource(
                                            if (permissionRequestedOnce && isPermanentlyDenied) {
                                                R.string.perm_open_settings_bn
                                            } else {
                                                R.string.perm_grant_camera_bn
                                            }
                                        )
                                    )
                                }
                            }

                            AppleGlassCircleButtonSurface(modifier = Modifier.size(52.dp)) {
                                IconButton(
                                    onClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        TeachingOverlayCoordinator.openStudyView(context)
                                        onClose()
                                    },
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .minimumInteractiveComponentSize()
                                        .testTag("vision_fallback_study_btn")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.MenuBook,
                                        contentDescription = stringResource(R.string.desc_study_view)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        LaunchedEffect(flashEnabled, boundCamera) {
            runCatching {
                boundCamera?.cameraControl?.enableTorch(flashEnabled)
            }
        }

        val overlayMarks = if (
            uiState.activeFilterCategory == VisionFilterCategory.HAND ||
            uiState.activeFilterCategory == VisionFilterCategory.PEN
        ) {
            uiState.cameraMarks
        } else {
            emptyList()
        }

        VisionCameraOverlayCompose(
            marks = overlayMarks,
            selectedMarkIds = uiState.selectedCameraMarkIds,
            mathSteps = uiState.mathSteps,
            analysisSummary = uiState.analysisSummary,
            previewMetrics = previewMetrics,
            isPaused = uiState.isCameraPaused,
            isAnalyzing = uiState.isCameraAnalyzing,
            flashEnabled = flashEnabled,
            onSelectMark = { markId -> viewModel.toggleCameraMark(markId) },
            onCapture = triggerCapture,
            onFlipCamera = {
                useFrontCamera = !useFrontCamera
                VisionCameraCoordinator.onCameraSessionFlip()
            },
            onToggleFlash = {
                flashEnabled = !flashEnabled
                runCatching { boundCamera?.cameraControl?.enableTorch(flashEnabled) }
            },
            onTogglePause = { viewModel.toggleCameraPause() },
            onClearMarks = {
                engine.clear()
                viewModel.clearCameraMarks()
            },
            onClose = onClose,
            errorMessageBn = uiState.errorMessageBn,
            onRetryError = { viewModel.retryError(context) },
            onDismissError = { viewModel.dismissError() },
            onCorrectSelected = { viewModel.correctSelectedCameraMarks() },
            isBookContinuous = isBookContinuous,
            onToggleBookContinuous = { VisionCameraCoordinator.toggleBookContinuous() },
            onNextBookLine = { VisionCameraCoordinator.stepBookLineNext() },
            activeFilter = uiState.activeFilterCategory,
            onSelectFilter = { cat ->
                viewModel.setFilterCategory(cat)
                if (cat == VisionFilterCategory.ALL || cat == VisionFilterCategory.OBJECTS) {
                    engine.requestLocate("all prominent objects in view")
                }
            },
            isContinuousTrackingEnabled = uiState.isContinuousTrackingEnabled,
            onToggleContinuousTracking = { viewModel.toggleContinuousTracking() },
            trackingStatusNoticeBn = uiState.trackingStatusNoticeBn,
            yellowCircle = uiState.yellowCircle,
            onDrawYellowCircle = { circle -> viewModel.submitYellowCircle(circle) }
        )
    }
}
