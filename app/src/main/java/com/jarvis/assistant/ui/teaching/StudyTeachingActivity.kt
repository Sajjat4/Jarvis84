package com.jarvis.assistant.ui.teaching

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import com.jarvis.assistant.R
import com.jarvis.assistant.teaching.QuizItem
import com.jarvis.assistant.teaching.QuizOption
import com.jarvis.assistant.teaching.TeachingOverlayCoordinator
import com.jarvis.assistant.teaching.TeachingSurfaceMode
import com.jarvis.assistant.teaching.TeachingVisionViewModel
import com.jarvis.assistant.ui.theme.JarvisComposeTheme
import com.jarvis.assistant.ui.theme.LocalJarvisGlass
import com.jarvis.assistant.vision.camera.VisionCameraActivity

class StudyTeachingActivity : ComponentActivity() {

    private val viewModel: TeachingVisionViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        TeachingOverlayCoordinator.setSurfaceMode(TeachingSurfaceMode.TEACHING_IN_APP)

        setContent {
            val uiState by viewModel.uiState.collectAsState()
            val sections = remember(uiState.studyBodyText) {
                buildStudySections(uiState.studyBodyText)
            }

            JarvisComposeTheme(context = this) {
                val glass = LocalJarvisGlass.current
                val bgBrush = if (glass.isDark) {
                    Brush.verticalGradient(listOf(Color(0xFF070914), Color(0xFF0F172A)))
                } else {
                    Brush.verticalGradient(listOf(Color(0xFFEEF2F9), Color(0xFFE2E8F0)))
                }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(bgBrush)
                ) {
                    StudyTeachingScreen(
                        title = uiState.studyTitle,
                        sections = sections,
                        focusEngine = TeachingOverlayCoordinator.focusEngine,
                        highlightEngine = TeachingOverlayCoordinator.highlightEngine,
                        quizEngine = TeachingOverlayCoordinator.quizEngine,
                        audioSyncEngine = TeachingOverlayCoordinator.audioSyncEngine,
                        onBack = { finish() },
                        onOpenCamera = { viewModel.openCamera(this@StudyTeachingActivity) },
                        onStartAudioSync = { text -> viewModel.startAudioSync(text) },
                        onStartSampleQuiz = {
                            val first = sections.firstOrNull()
                            val sample = QuizItem(
                                id = "study_quiz_1",
                                prompt = "এই বাক্যে মূল ক্রিয়া (Main Verb) কোন শব্দটি?",
                                options = listOf(
                                    QuizOption("a", "analyze", true),
                                    QuizOption("b", "yesterday", false, "এটি সময়বাচক ক্রিয়া-বিশেষণ (Adverb of time), মূল ক্রিয়া নয়।"),
                                    QuizOption("c", "carefully", false, "এটি ক্রিয়ার ধরন বোঝানো Adverb, মূল ক্রিয়া নয়।")
                                ),
                                vocabularyNote = "Analyze অর্থ কোনো বিষয় বা তথ্যকে অংশে অংশে ভাগ করে গভীরভাবে বিশ্লেষণ করা।",
                                meaningNote = "জটিল কোনো তথ্য বা সমস্যাকে সহজ ধাপে ভেঙে বোঝা।",
                                grammarNote = "এটি একটি Transitive Verb, যার পরে সরাসরি Object বসে।",
                                exampleNote = "উদাহরণ: Scientists analyze the spectrum before concluding.",
                                targetId = first?.id.orEmpty()
                            )
                            viewModel.startQuiz(listOf(sample), continuous = false)
                        }
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        if (TeachingOverlayCoordinator.surfaceMode.value == TeachingSurfaceMode.TEACHING_IN_APP) {
            TeachingOverlayCoordinator.setSurfaceMode(TeachingSurfaceMode.NONE)
        }
        super.onDestroy()
    }

    private fun buildStudySections(rawBody: String): List<StudySectionItem> {
        val text = rawBody.trim().ifBlank {
            "সালোকসংশ্লেষণ (Photosynthesis) প্রক্রিয়ায় উদ্ভিদ আলোক শক্তিকে ক্লোরোপ্লাস্টের ভেতর রাসায়নিক শক্তিতে রূপান্তর করে।\n\n" +
                "শব্দভাণ্ডারে chlorophyll বলতে সবুজ রঞ্জক এবং glucose বলতে উৎপন্ন শর্করা বোঝায়।\n\n" +
                "ব্যাকরণের ক্ষেত্রে passive গঠন ব্যবহার করলে কাজের কর্তার চেয়ে প্রক্রিয়াটি বেশি গুরুত্ব পায়।"
        }
        return text.split(Regex("\\n\\s*\\n"))
            .mapIndexedNotNull { idx, para ->
                val clean = para.trim()
                if (clean.isEmpty()) null
                else StudySectionItem(
                    id = "section_$idx",
                    title = if (idx == 0) {
                        getString(R.string.study_passage_active_title)
                    } else {
                        getString(R.string.study_section_prefix, idx + 1)
                    },
                    body = clean
                )
            }
    }
}
