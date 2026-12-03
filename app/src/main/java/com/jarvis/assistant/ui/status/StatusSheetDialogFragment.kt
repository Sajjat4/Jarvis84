package com.jarvis.assistant.ui.status

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.jarvis.assistant.R
import com.jarvis.assistant.automation.session.SessionStateManager
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.teaching.QuizState
import com.jarvis.assistant.teaching.TeachingOverlayCoordinator
import com.jarvis.assistant.teaching.TeachingVisionUiState
import com.jarvis.assistant.teaching.TeachingVisionViewModel
import com.jarvis.assistant.ui.home.MainActivity
import com.jarvis.assistant.ui.offline.OfflineAiHubActivity
import com.jarvis.assistant.ui.theme.AppleGlassCircleButtonSurface
import com.jarvis.assistant.ui.theme.AppleGlassPillSurface
import com.jarvis.assistant.ui.theme.JarvisComposeTheme
import com.jarvis.assistant.ui.theme.LocalJarvisGlass
import com.jarvis.assistant.vision.camera.VisionCameraActivity

/**
 * Apple-style transparent glass Status View opened when tapping the main orb on Home.
 * Includes live status telemetry + icon-only glass actions including Vision Camera & Offline AI Hub.
 */
class StatusSheetDialogFragment : BottomSheetDialogFragment() {

    companion object {
        const val TAG = "StatusSheetDialogFragment"
    }

    private val teachingViewModel: TeachingVisionViewModel by lazy {
        ViewModelProvider(this)[TeachingVisionViewModel::class.java]
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val dialog = super.onCreateDialog(savedInstanceState) as BottomSheetDialog
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        return dialog
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val ctx = requireContext()
        return ComposeView(ctx).apply {
            setViewCompositionStrategy(
                ViewCompositionStrategy.DisposeOnLifecycleDestroyed(viewLifecycleOwner)
            )
            setContent {
                val uiState by teachingViewModel.uiState.collectAsState()
                JarvisComposeTheme(context = ctx) {
                    StatusSheetContent(
                        teachingUiState = uiState,
                        onOpenCamera = {
                            dismissAllowingStateLoss()
                            VisionCameraActivity.start(ctx)
                        },
                        onOpenStudy = {
                            dismissAllowingStateLoss()
                            TeachingOverlayCoordinator.openStudyView(ctx)
                        },
                        onOpenOfflineHub = {
                            dismissAllowingStateLoss()
                            OfflineAiHubActivity.start(ctx)
                        },
                        onToggleMic = {
                            (activity as? MainActivity)?.handleMicOrOrbClick()
                        },
                        onStopTeaching = {
                            teachingViewModel.stopAll()
                        },
                        onClose = { dismissAllowingStateLoss() }
                    )
                }
            }
        }
    }
}

@Composable
fun StatusSheetContent(
    onOpenCamera: () -> Unit,
    onOpenStudy: () -> Unit,
    onOpenOfflineHub: () -> Unit = {},
    onToggleMic: () -> Unit,
    onStopTeaching: () -> Unit,
    onClose: () -> Unit,
    teachingUiState: TeachingVisionUiState? = null
) {
    val glass = LocalJarvisGlass.current
    val haptic = LocalHapticFeedback.current
    val isSessionOn by JarvisConversationService.isSessionOn.collectAsState()
    val isMicMuted by JarvisConversationService.isMicMuted.collectAsState()
    val connection by JarvisConversationService.connectionStatus.collectAsState()
    val syncStateFallback by TeachingOverlayCoordinator.audioSyncEngine.syncState.collectAsState()
    val quizStateFallback by TeachingOverlayCoordinator.quizEngine.state.collectAsState()
    val syncState = teachingUiState?.audioSyncState ?: syncStateFallback
    val quizState = teachingUiState?.quizState ?: quizStateFallback
    val orbDetail by SessionStateManager.orbStatusDetail.collectAsState()
    val offlineStatus by com.jarvis.assistant.offline.OfflineBrainRouter.brainStatus.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.navigationBars)
            .padding(horizontal = 16.dp, vertical = 14.dp)
            .testTag("status_sheet_root"),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        AppleGlassPillSurface(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 540.dp),
            cornerRadius = 28.dp,
            tonal = true
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (isSessionOn) {
                                stringResource(R.string.status_live_title, connection)
                            } else {
                                stringResource(R.string.status_standby_title)
                            },
                            style = MaterialTheme.typography.titleMedium,
                            color = glass.primaryInk
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        val statusSubtitle = when {
                            quizState is QuizState.ContinuousRunning -> stringResource(R.string.status_continuous_active)
                            quizState !is QuizState.Idle -> stringResource(R.string.status_quiz_active)
                            syncState.isPlaying -> stringResource(R.string.status_audio_sync_active, syncState.sourceLabel)
                            orbDetail.isNotBlank() -> orbDetail
                            offlineStatus.effectiveOfflineActive -> offlineStatus.statusDetailBn
                            else -> stringResource(R.string.status_default_hint)
                        }
                        Text(
                            text = statusSubtitle,
                            style = MaterialTheme.typography.bodyMedium,
                            color = glass.secondaryInk
                        )
                    }
                    AppleGlassCircleButtonSurface(modifier = Modifier.size(48.dp)) {
                        IconButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onClose()
                            },
                            modifier = Modifier
                                .fillMaxSize()
                                .minimumInteractiveComponentSize()
                                .testTag("status_close_btn")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = stringResource(R.string.desc_close_status)
                            )
                        }
                    }
                }

                // Icon-only floating Apple glass actions (no heavy solid buttons, no text labels)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AppleGlassCircleButtonSurface(
                        modifier = Modifier.size(52.dp),
                        activeTint = glass.accentCyan
                    ) {
                        IconButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onOpenCamera()
                            },
                            modifier = Modifier
                                .fillMaxSize()
                                .minimumInteractiveComponentSize()
                                .testTag("status_camera_btn")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.PhotoCamera,
                                contentDescription = stringResource(R.string.desc_vision_camera)
                            )
                        }
                    }

                    AppleGlassCircleButtonSurface(modifier = Modifier.size(52.dp)) {
                        IconButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onOpenStudy()
                            },
                            modifier = Modifier
                                .fillMaxSize()
                                .minimumInteractiveComponentSize()
                                .testTag("status_study_btn")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.MenuBook,
                                contentDescription = stringResource(R.string.desc_study_view)
                            )
                        }
                    }

                    AppleGlassCircleButtonSurface(
                        modifier = Modifier.size(52.dp),
                        activeTint = if (offlineStatus.effectiveOfflineActive) Color(0xFF06B6D4) else null
                    ) {
                        IconButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onOpenOfflineHub()
                            },
                            modifier = Modifier
                                .fillMaxSize()
                                .minimumInteractiveComponentSize()
                                .testTag("status_offline_hub_btn")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Memory,
                                contentDescription = stringResource(R.string.desc_offline_hub_bn)
                            )
                        }
                    }

                    AppleGlassCircleButtonSurface(
                        modifier = Modifier.size(52.dp),
                        activeTint = if (isSessionOn && !isMicMuted) Color(0xFF10B981) else glass.wrongAccent
                    ) {
                        IconButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onToggleMic()
                            },
                            modifier = Modifier
                                .fillMaxSize()
                                .minimumInteractiveComponentSize()
                                .testTag("status_mic_btn")
                        ) {
                            Icon(
                                imageVector = if (isSessionOn && !isMicMuted) Icons.Rounded.Mic else Icons.Rounded.MicOff,
                                contentDescription = stringResource(R.string.desc_toggle_mic)
                            )
                        }
                    }

                    if (quizState !is QuizState.Idle || syncState.isPlaying) {
                        AppleGlassCircleButtonSurface(
                            modifier = Modifier.size(52.dp),
                            activeTint = glass.wrongAccent
                        ) {
                            IconButton(
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    onStopTeaching()
                                },
                                modifier = Modifier
                                    .fillMaxSize()
                                    .minimumInteractiveComponentSize()
                                    .testTag("status_stop_teaching_btn")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Stop,
                                    contentDescription = stringResource(R.string.desc_quiz_stop)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
