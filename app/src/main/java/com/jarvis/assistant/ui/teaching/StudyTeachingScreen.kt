package com.jarvis.assistant.ui.teaching

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Quiz
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.R
import com.jarvis.assistant.teaching.AudioSyncEngine
import com.jarvis.assistant.teaching.HighlightCategory
import com.jarvis.assistant.teaching.HighlightEngine
import com.jarvis.assistant.teaching.HighlightRangeSpec
import com.jarvis.assistant.teaching.PointerAndHighlightOverlay
import com.jarvis.assistant.teaching.QuizEngine
import com.jarvis.assistant.teaching.SmartFocusEngine
import com.jarvis.assistant.teaching.TeachingSurfaceMode
import com.jarvis.assistant.ui.theme.AppleGlassCircleButtonSurface
import com.jarvis.assistant.ui.theme.AppleGlassPillSurface
import com.jarvis.assistant.ui.theme.LocalJarvisGlass
import com.jarvis.assistant.ui.theme.LocalReduceMotion
import kotlinx.coroutines.launch

data class StudySectionItem(
    val id: String,
    val title: String,
    val body: String
)

@Composable
fun StudyTeachingScreen(
    title: String,
    sections: List<StudySectionItem>,
    focusEngine: SmartFocusEngine,
    highlightEngine: HighlightEngine,
    quizEngine: QuizEngine,
    audioSyncEngine: AudioSyncEngine,
    onBack: () -> Unit,
    onOpenCamera: () -> Unit,
    onStartAudioSync: (String) -> Unit,
    onStartSampleQuiz: () -> Unit,
    modifier: Modifier = Modifier
) {
    val glass = LocalJarvisGlass.current
    val reduceMotion = LocalReduceMotion.current
    val haptic = LocalHapticFeedback.current
    val listState: LazyListState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    val highlights by highlightEngine.highlights.collectAsState()
    val syncState by audioSyncEngine.syncState.collectAsState()
    val textLayouts = remember { mutableStateMapOf<String, TextLayoutResult>() }
    var layoutMutationVersion by remember { mutableIntStateOf(0) }

    BackHandler(onBack = onBack)

    DisposableEffect(sections, listState, reduceMotion) {
        fun matchIndex(targetId: String, queryText: String): Int {
            val byId = sections.indexOfFirst { it.id.equals(targetId, ignoreCase = true) }
            if (byId >= 0) return byId
            val cleanQuery = queryText.trim().lowercase()
            if (cleanQuery.isNotEmpty()) {
                return sections.indexOfFirst {
                    it.id.equals(cleanQuery, ignoreCase = true) ||
                        it.title.lowercase().contains(cleanQuery) ||
                        it.body.lowercase().contains(cleanQuery)
                }
            }
            return -1
        }
        focusEngine.setOffscreenScrollResolver(
            canResolve = { targetId, queryText -> matchIndex(targetId, queryText) >= 0 },
            scrollTo = { targetId, queryText ->
                val idx = matchIndex(targetId, queryText)
                if (idx >= 0) {
                    if (reduceMotion) {
                        listState.scrollToItem(idx)
                    } else {
                        listState.animateScrollToItem(idx)
                    }
                    true
                } else {
                    false
                }
            },
            isContainerScrolling = { listState.isScrollInProgress }
        )
        onDispose {
            focusEngine.setOffscreenScrollResolver(null, null, null)
            sections.forEach { focusEngine.unregisterTarget(it.id) }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .testTag("study_teaching_root")
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 680.dp)
                .align(Alignment.TopCenter)
        ) {
            // Apple-style floating glass top bar (icon-only controls, no heavy solid buttons)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                AppleGlassCircleButtonSurface(modifier = Modifier.size(48.dp)) {
                    IconButton(
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onBack()
                        },
                        modifier = Modifier
                            .fillMaxSize()
                            .minimumInteractiveComponentSize()
                            .testTag("study_back_btn")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.desc_back)
                        )
                    }
                }

                AppleGlassPillSurface(
                    modifier = Modifier.padding(horizontal = 10.dp),
                    cornerRadius = 20.dp
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.labelMedium,
                        color = glass.primaryInk,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppleGlassCircleButtonSurface(
                        modifier = Modifier.size(48.dp),
                        activeTint = if (syncState.isPlaying) glass.accentCyan else null
                    ) {
                        IconButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                if (syncState.isPlaying) {
                                    audioSyncEngine.stop()
                                } else {
                                    onStartAudioSync(sections.joinToString(" ") { it.body })
                                }
                            },
                            modifier = Modifier
                                .fillMaxSize()
                                .minimumInteractiveComponentSize()
                                .testTag("study_sync_btn")
                        ) {
                            Icon(
                                imageVector = if (syncState.isPlaying) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                                contentDescription = stringResource(R.string.desc_toggle_audio_sync)
                            )
                        }
                    }

                    AppleGlassCircleButtonSurface(modifier = Modifier.size(48.dp)) {
                        IconButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onStartSampleQuiz()
                            },
                            modifier = Modifier
                                .fillMaxSize()
                                .minimumInteractiveComponentSize()
                                .testTag("study_quiz_btn")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Quiz,
                                contentDescription = stringResource(R.string.desc_start_quiz)
                            )
                        }
                    }

                    AppleGlassCircleButtonSurface(modifier = Modifier.size(48.dp)) {
                        IconButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onOpenCamera()
                            },
                            modifier = Modifier
                                .fillMaxSize()
                                .minimumInteractiveComponentSize()
                                .testTag("study_camera_btn")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.PhotoCamera,
                                contentDescription = stringResource(R.string.desc_vision_camera)
                            )
                        }
                    }
                }
            }

            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("study_lazy_column"),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 140.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                itemsIndexed(sections, key = { _, item -> item.id }) { index, item ->
                    val sectionHighlights = remember(highlights, item.id) {
                        highlights.filter {
                            it.targetId == item.id || it.targetId == "study_body"
                        }
                    }

                    AppleGlassPillSurface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .onGloballyPositioned { coords ->
                                focusEngine.registerTarget(
                                    id = item.id,
                                    textContent = "${item.title} ${item.body}",
                                    coordinates = coords,
                                    scrollToTarget = {
                                        if (reduceMotion) {
                                            listState.scrollToItem(index)
                                        } else {
                                            listState.animateScrollToItem(index)
                                        }
                                    },
                                    isScrollInProgress = { listState.isScrollInProgress }
                                )
                                layoutMutationVersion++
                            }
                            .testTag("study_item_${item.id}"),
                        cornerRadius = 22.dp
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            if (item.title.isNotBlank()) {
                                Text(
                                    text = item.title,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = glass.primaryInk
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                            }

                            val layout = textLayouts[item.id]
                            val highlightBoxes = remember(layout, sectionHighlights, item.body) {
                                if (layout != null) {
                                    HighlightEngine.computeLayoutHighlightBoxes(
                                        textLayoutResult = layout,
                                        specs = sectionHighlights,
                                        textLength = item.body.length
                                    )
                                } else {
                                    emptyList()
                                }
                            }

                            Text(
                                text = item.body,
                                style = MaterialTheme.typography.bodyLarge,
                                color = glass.primaryInk,
                                onTextLayout = { result ->
                                    textLayouts[item.id] = result
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .drawBehind {
                                        highlightBoxes.forEach { box ->
                                            val baseColor = when (box.category) {
                                                HighlightCategory.VOCABULARY -> glass.vocabHighlight
                                                HighlightCategory.GRAMMAR -> glass.grammarHighlight
                                                HighlightCategory.AUDIO_SYNC -> glass.syncHighlight
                                                HighlightCategory.QUIZ_CORRECT -> glass.correctTint
                                                HighlightCategory.QUIZ_WRONG -> glass.wrongTint
                                                HighlightCategory.IMPORTANT -> glass.syncHighlight
                                            }
                                            drawRoundRect(
                                                color = baseColor.copy(alpha = box.alpha),
                                                topLeft = box.rect.topLeft,
                                                size = box.rect.size,
                                                cornerRadius = CornerRadius(box.cornerRadiusPx, box.cornerRadiusPx)
                                            )
                                        }
                                    }
                                    .testTag("study_text_${item.id}")
                            )
                        }
                    }
                }
            }
        }

        // Overlay sits strictly in the exact same parent coordinate space so Local -> Window -> Overlay aligns 1:1
        PointerAndHighlightOverlay(
            focusEngine = focusEngine,
            highlightEngine = highlightEngine,
            quizEngine = quizEngine,
            surfaceMode = TeachingSurfaceMode.TEACHING_IN_APP,
            layoutMutationVersion = layoutMutationVersion
        )
    }
}
