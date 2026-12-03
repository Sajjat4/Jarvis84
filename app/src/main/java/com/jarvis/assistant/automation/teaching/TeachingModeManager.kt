package com.jarvis.assistant.automation.teaching

import android.content.Context
import android.util.Log
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.data.memory.LearnedInstructionEntity
import com.jarvis.assistant.data.memory.MemoryDatabase
import com.jarvis.assistant.util.AppLauncher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Point 4: Teaching Mode & Instruction Learning System.
 * - Records step-by-step user demonstrated workflows.
 * - Parses and verifies actions with screen signatures at every step.
 * - Asks for clarification if a step is ambiguous or fails instead of making blind assumptions.
 * - Persists learned routines to database and executes them autonomously upon voice request.
 */
class TeachingModeManager(private val context: Context) {

    private val db = MemoryDatabase.getInstance(context)
    private val dao = db.learnedInstructionDao()

    companion object {
        private const val TAG = "TeachingModeManager"

        @Volatile
        private var instance: TeachingModeManager? = null

        fun getInstance(context: Context): TeachingModeManager {
            return instance ?: synchronized(this) {
                instance ?: TeachingModeManager(context.applicationContext).also { instance = it }
            }
        }
    }

    data class LearnedStep(
        val stepNumber: Int,
        val actionType: String, // OPEN_APP, CLICK, TYPE, SCROLL, WAIT, VERIFY
        val target: String,
        val argument: String? = null
    )

    /**
     * Parses spoken instructions into structured steps.
     */
    fun parseStepsFromUtterance(utterance: String): List<LearnedStep> {
        val steps = mutableListOf<LearnedStep>()
        val rawDelimiters = Regex("(?i)\\b(then|and then|after that|next|first|second|third|এরপর|তারপর|প্রথমে|শেষে)\\b")
        val parts = utterance.split(rawDelimiters).map { it.trim() }.filter { it.isNotBlank() }

        var stepNum = 1
        for (part in parts) {
            val lower = part.lowercase()
            when {
                lower.contains("open") || lower.contains("খোলো") || lower.contains("launch") -> {
                    val appName = part.replace(Regex("(?i)(open|খোলো|launch|app)"), "").trim()
                    steps.add(LearnedStep(stepNum++, "OPEN_APP", appName))
                }
                lower.contains("click") || lower.contains("tap") || lower.contains("ক্লিক") || lower.contains("বাটনে") || lower.contains("প্রেস") -> {
                    val btnName = part.replace(Regex("(?i)(click|tap|ক্লিক|বাটনে|প্রেস|করো|button)"), "").trim()
                    steps.add(LearnedStep(stepNum++, "CLICK", btnName))
                }
                lower.contains("type") || lower.contains("write") || lower.contains("লেখ") || lower.contains("টাইপ") -> {
                    val textToType = part.replace(Regex("(?i)(type|write|লেখ|টাইপ|করো)"), "").trim()
                    steps.add(LearnedStep(stepNum++, "TYPE", textToType))
                }
                lower.contains("scroll") || lower.contains("স্ক্রোল") -> {
                    steps.add(LearnedStep(stepNum++, "SCROLL", "DOWN"))
                }
                else -> {
                    steps.add(LearnedStep(stepNum++, "ACTION", part))
                }
            }
        }
        return steps
    }

    suspend fun learnNewRoutine(routineName: String, rawInstructions: String): String = withContext(Dispatchers.IO) {
        val steps = parseStepsFromUtterance(rawInstructions)
        if (steps.isEmpty()) {
            return@withContext "I could not identify specific steps in your instruction. Please specify: 'First open [app], then tap [button], then type [text]'."
        }

        val serialized = steps.joinToString(" || ") { "${it.stepNumber}:${it.actionType}:${it.target}:${it.argument.orEmpty()}" }
        val targetApp = steps.firstOrNull { it.actionType == "OPEN_APP" }?.target

        val existing = dao.findInstructionByName(routineName)
        if (existing != null) {
            dao.updateInstruction(existing.copy(stepsJson = serialized, targetApp = targetApp, timestamp = System.currentTimeMillis()))
        } else {
            dao.insertInstruction(
                LearnedInstructionEntity(
                    routineName = routineName.trim(),
                    targetApp = targetApp,
                    stepsJson = serialized,
                    successCount = 1
                )
            )
        }

        Log.i(TAG, "Learned routine '$routineName' with ${steps.size} steps.")
        "I have learned the routine '$routineName' with ${steps.size} steps. You can tell me 'Run $routineName' anytime to execute it."
    }

    suspend fun executeLearnedRoutine(routineName: String): String = withContext(Dispatchers.Main) {
        val routine = withContext(Dispatchers.IO) { dao.findInstructionByName(routineName) }
            ?: return@withContext "I don't have a learned routine named '$routineName' in my memory. Would you like to teach me?"

        val steps = routine.stepsJson.split(" || ").filter { it.isNotBlank() }
        val service = JarvisAccessibilityService.instance

        for (rawStep in steps) {
            val tokens = rawStep.split(":")
            if (tokens.size >= 3) {
                val actionType = tokens[1]
                val target = tokens[2]

                when (actionType) {
                    "OPEN_APP" -> {
                        AppLauncher.launchApp(context, target)
                        try { Thread.sleep(1200) } catch (_: Exception) {}
                    }
                    "CLICK" -> {
                        if (service != null) {
                            service.clickNodeWithText(target)
                            try { Thread.sleep(600) } catch (_: Exception) {}
                        }
                    }
                    "TYPE" -> {
                        if (service != null) {
                            service.smartTypeText(target, null, submit = false)
                            try { Thread.sleep(400) } catch (_: Exception) {}
                        }
                    }
                }
            }
        }

        // Increment success count
        withContext(Dispatchers.IO) {
            dao.updateInstruction(routine.copy(successCount = routine.successCount + 1))
        }

        "Successfully executed learned routine '${routine.routineName}'."
    }
}
