package com.jarvis.assistant.teaching

import android.content.Context
import com.jarvis.assistant.vision.camera.CameraControlAction
import com.jarvis.assistant.vision.camera.VisionCameraCoordinator
import java.util.Locale

/**
 * Zero-latency local voice command router for Smart Teaching, Quiz State Machine,
 * Continuous Mode, and Vision Camera controls.
 *
 * Returns a concise Bengali confirmation message if handled locally, or null to let
 * normal Jarvis conversation / automation proceed untouched.
 */
object TeachingVoiceCommandRouter {

    fun tryHandleLocalCommand(context: Context, rawUtterance: String): String? {
        val clean = rawUtterance
            .replace(Regex("(?i)^(hey jarvis|hi jarvis|hello jarvis|ok jarvis|jarvis|জারভিস)[,\\s]*"), "")
            .trim()
            .lowercase(Locale.ROOT)
        if (clean.isBlank()) return null

        val quizState = TeachingOverlayCoordinator.quizEngine.state.value
        val isQuizActive = quizState !is QuizState.Idle
        val isCameraActive = VisionCameraCoordinator.isCameraOpen.value
        val isTeachingActive = isQuizActive ||
            TeachingOverlayCoordinator.audioSyncEngine.syncState.value.isPlaying ||
            TeachingOverlayCoordinator.surfaceMode.value != TeachingSurfaceMode.NONE

        // 1. Vision Camera voice triggers (work anytime with 0 latency)
        if (matchesAny(
                clean,
                "open camera", "open vision camera", "start vision camera", "vision camera",
                "ক্যামেরা খোলো", "ভিশন ক্যামেরা", "ক্যামেরা অন করো", "ক্যামেরা চালু করো", "খাতা দেখো"
            )
        ) {
            VisionCameraCoordinator.handleCameraControlTool(context, CameraControlAction.OPEN)
            return "ভিশন ক্যামেরা চালু করা হয়েছে।"
        }

        if (isCameraActive && matchesAny(
                clean,
                "close camera", "stop camera", "ক্যামেরা বন্ধ", "ক্যামেরা অফ", "বন্ধ করো ক্যামেরা"
            )
        ) {
            VisionCameraCoordinator.handleCameraControlTool(context, CameraControlAction.CLOSE)
            return "ভিশন ক্যামেরা বন্ধ করা হয়েছে।"
        }

        if (isCameraActive && matchesAny(
                clean,
                "capture", "scan", "analyze", "ছবি তোলো", "স্ক্যান করো", "বিশ্লেষণ করো", "দেখো"
            )
        ) {
            VisionCameraCoordinator.handleCameraControlTool(context, CameraControlAction.CAPTURE)
            return "ছবি তুলে বিশ্লেষণ করা হচ্ছে।"
        }

        if (isCameraActive && matchesAny(
                clean,
                "next line", "পরের লাইন", "পরের লাইনটা", "পরবর্তী লাইন"
            )
        ) {
            VisionCameraCoordinator.stepBookLineNext()
            return "পরের লাইন পড়া হচ্ছে।"
        }

        if (isCameraActive && matchesAny(
                clean,
                "continuous", "কন্টিনিউয়াস", "কন্টিনিউয়াস", "ধারাবাহিক", "পড়তে থাকো", "পড়তে থাকো"
            )
        ) {
            VisionCameraCoordinator.toggleBookContinuous(forceOn = true)
            return "ধারাবাহিক পড়া চালু করা হয়েছে।"
        }

        if (isCameraActive && matchesAny(
                clean,
                "সবকিছু মার্ক", "সব কিছু মার্ক", "সব অবজেক্ট মার্ক", "mark everything", "mark all objects", "reset marks", "রিসেট মার্ক"
            )
        ) {
            VisionCameraCoordinator.applySpokenInstruction(rawUtterance)
            return "দৃশ্যমান সব লক্ষ্যবস্তু মার্ক করা হচ্ছে।"
        }

        if (isCameraActive && matchesAny(
                clean,
                "ট্র্যাকিং চালু", "enable tracking", "start tracking"
            )
        ) {
            VisionCameraCoordinator.setContinuousTracking(true)
            return "রিয়েল-টাইম অবজেক্ট ট্র্যাকিং চালু রাখা হয়েছে।"
        }

        if (isCameraActive && matchesAny(
                clean,
                "ট্র্যাকিং বন্ধ", "stop tracking", "disable tracking"
            )
        ) {
            VisionCameraCoordinator.setContinuousTracking(false)
            return "রিয়েল-টাইম অবজেক্ট ট্র্যাকিং বন্ধ করা হয়েছে।"
        }

        if (isCameraActive && matchesAny(
                clean,
                "এই মার্কটা ক্লিয়ার", "এই মার্কটা ক্লিয়ার", "সব মার্ক ক্লিয়ার", "clear marks", "clear mark"
            )
        ) {
            VisionCameraCoordinator.clearMarks()
            return "ক্যামেরার মার্কগুলো ক্লিয়ার করা হয়েছে।"
        }

        if (isCameraActive && matchesAny(
                clean,
                "মার্ক সরাও", "উপর মার্ক সরাও", "remove mark", "unmark"
            )
        ) {
            VisionCameraCoordinator.unmarkSelectedOrQuery(clean)
            return "নির্বাচিত বস্তুর উপর থেকে মার্ক সরানো হয়েছে।"
        }

        if (isCameraActive && matchesAny(
                clean,
                "অন্য পেনটা সিলেক্ট", "অন্য কলমটা সিলেক্ট", "select the other", "other pen", "অন্যটা সিলেক্ট"
            )
        ) {
            val cycled = VisionCameraCoordinator.selectOtherMatching(clean)
            return if (cycled != null) {
                "পরবর্তী ${cycled.label.ifBlank { "বস্তুটি" }} সিলেক্ট করা হয়েছে।"
            } else {
                "ক্যামেরায় বিকল্প বস্তু খুঁজে বিশ্লেষণ করছি।"
            }
        }

        if (isCameraActive && matchesAny(
                clean,
                "শুধু মানুষ", "mark only people", "only person", "only people"
            )
        ) {
            VisionCameraCoordinator.setFilterCategory(com.jarvis.assistant.vision.camera.VisionFilterCategory.PERSON)
            return "শুধু মানুষগুলোকে আলাদা করে মার্ক করা হচ্ছে।"
        }

        if (isCameraActive && matchesAny(
                clean,
                "আমার হাতটা মার্ক", "হাতটা মার্ক", "mark my hand", "শুধু হাত"
            )
        ) {
            VisionCameraCoordinator.setFilterCategory(com.jarvis.assistant.vision.camera.VisionFilterCategory.HAND)
            VisionCameraCoordinator.applySpokenInstruction(rawUtterance)
            return "হাতের আকৃতি ও আঙ্গুলের জয়েন্ট অনুসরণ করে মার্ক করা হচ্ছে।"
        }

        if (isCameraActive && matchesAny(
                clean,
                "এটা কী", "এটা কি", "ওইটা কী", "ওইটা কি", "এইটা কী", "এইটা কি",
                "what is this", "what's this", "what is that", "what's that"
            )
        ) {
            val activeCircle = VisionCameraCoordinator.activeOrRecentYellowCircle()
            if (activeCircle != null) {
                VisionCameraCoordinator.applySpokenInstruction(rawUtterance)
                val enclosed = com.jarvis.assistant.vision.camera.YellowCircleGestureMath
                    .findEnclosedOrNearestMark(activeCircle, VisionCameraCoordinator.marks.value)
                return if (enclosed != null && enclosed.label.isNotBlank()) {
                    "গোল দাগের মধ্যে থাকা বস্তুটি হলো ${enclosed.label}।"
                } else {
                    "গোল দাগে চিহ্নিত অংশটি দেখে বলছি।"
                }
            }
            val hasMarks = VisionCameraCoordinator.marks.value.isNotEmpty()
            return if (hasMarks && VisionCameraCoordinator.selectedMarkIds.value.isNotEmpty()) {
                VisionCameraCoordinator.describeSelectedOrScene()
            } else {
                VisionCameraCoordinator.captureAndAnalyze(focusHint = rawUtterance)
                if (hasMarks) VisionCameraCoordinator.describeSelectedOrScene()
                else "ক্যামেরার সামনে থাকা বস্তুটি দেখে বলছি।"
            }
        }

        if (isCameraActive && matchesAny(
                clean,
                "আকৃতি অনুসরণ", "পেনটা মার্ক", "কলমটা মার্ক", "ফোনটা ট্র্যাক", "বইটা সিলেক্ট",
                "অবজেক্টটা ফলো", "যা বলছি", "এটা মার্ক", "ওইটা মার্ক", "গোল দাগ",
                "mark the pen", "track this phone", "select the book",
                "follow this object", "follow its shape", "mark following",
                "mark what i'm talking", "mark what i am talking", "mark this"
            )
        ) {
            val picked = VisionCameraCoordinator.selectByQuery(clean)
            VisionCameraCoordinator.applySpokenInstruction(rawUtterance)
            return if (picked != null) {
                "${picked.label.ifBlank { "লক্ষ্যবস্তু" }} তার আকৃতি অনুযায়ী মার্ক ও ট্র্যাক করা হচ্ছে।"
            } else {
                "লক্ষ্যবস্তুটি শনাক্ত করে আকৃতি অনুযায়ী মার্ক করছি।"
            }
        }

        // 2. Continuous mode voice triggers ("Continuous" / "কন্টিনিউয়াস")
        if (matchesAny(
                clean,
                "continuous", "continuous mode", "auto mode",
                "কন্টিনিউয়াস", "কন্টিনিউয়াস", "একটানা", "টানা চালাও", "নিজে নিজে পড়ো"
            )
        ) {
            if (isQuizActive) {
                TeachingOverlayCoordinator.quizEngine.switchToContinuous()
                return "কন্টিনিউয়াস মোড চালু করা হয়েছে।"
            }
            // Start continuous study if study body exists
            val body = TeachingOverlayCoordinator.studyBodyText.value.trim()
            if (body.isNotBlank()) {
                val items = buildContinuousItemsFromText(body)
                if (items.isNotEmpty()) {
                    TeachingOverlayCoordinator.startQuiz(items, continuous = true, context = context)
                    return "কন্টিনিউয়াস টিচিং শুরু হয়েছে।"
                }
            }
        }

        if (isCameraActive && matchesAny(clean, "থামো", "বিরতি", "stop reading", "pause")) {
            VisionCameraCoordinator.stopBookContinuous()
            return "পড়া থামানো হয়েছে।"
        }

        if (!isTeachingActive) return null

        // 3. Step-by-step Next / Pause / Resume / Repeat / Stop with 0 latency
        return when {
            matchesAny(clean, "next", "next step", "পরেরটা", "পরের ধাপ", "সামনে যাও", "এগিয়ে যাও") -> {
                if (isQuizActive) {
                    TeachingOverlayCoordinator.quizEngine.nextStep()
                    "পরবর্তী ধাপে যাওয়া হয়েছে।"
                } else null
            }
            matchesAny(clean, "pause", "থামো", "বিরতি", "একটু থামো") -> {
                if (isQuizActive) TeachingOverlayCoordinator.quizEngine.pause()
                TeachingOverlayCoordinator.audioSyncEngine.pause()
                "বিরতি দেওয়া হয়েছে।"
            }
            matchesAny(clean, "resume", "continue", "আবার শুরু", "চালু করো", "চালিয়ে যাও") -> {
                if (isQuizActive) TeachingOverlayCoordinator.quizEngine.resume()
                TeachingOverlayCoordinator.audioSyncEngine.resume()
                "আবার চালু করা হয়েছে।"
            }
            matchesAny(clean, "repeat", "আবার বলো", "রিপিট") -> {
                if (isQuizActive) {
                    TeachingOverlayCoordinator.quizEngine.repeat()
                    "বর্তমান ধাপ আবার শোনানো হচ্ছে।"
                } else null
            }
            matchesAny(clean, "stop", "stop teaching", "stop quiz", "থামাও", "বন্ধ করো") -> {
                TeachingOverlayCoordinator.stopAllWork()
                "টিচিং ও কুইজ বন্ধ করা হয়েছে।"
            }
            else -> null
        }
    }

    private fun matchesAny(clean: String, vararg phrases: String): Boolean {
        return phrases.any { phrase ->
            clean == phrase || clean.contains(phrase)
        }
    }

    private fun buildContinuousItemsFromText(text: String): List<QuizItem> {
        val sentences = text.split(Regex("(?<=[.!?।])\\s+|\\n+"))
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .take(8)
        return sentences.mapIndexed { idx, sent ->
            val words = sent.split(Regex("\\s+")).filter { it.length > 2 }
            val keyWord = words.maxByOrNull { it.length } ?: sent.take(12)
            QuizItem(
                id = "cont_$idx",
                prompt = sent,
                options = listOf(
                    QuizOption("a", keyWord, true),
                    QuizOption("b", "অপ্রাসঙ্গিক শব্দ", false, "এই শব্দটি মূল বাক্যের প্রধান অংশ নয়।")
                ),
                vocabularyNote = "মূল শব্দ: $keyWord — বাক্যের মূল অর্থ বহন করে।",
                meaningNote = "বাক্যটির সহজ অর্থ: $sent",
                grammarNote = "বাক্যের গঠন ও ক্রিয়া-কর্মের সম্পর্ক লক্ষ্য করুন।",
                exampleNote = "উদাহরণ অনুশীলন: \"$sent\"",
                targetId = "section_0"
            )
        }
    }
}
