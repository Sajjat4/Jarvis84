package com.jarvis.assistant.vision

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.jarvis.assistant.background.JarvisConversationService

/**
 * Transparent helper activity to request MediaProjection permission on behalf of
 * background overlays (Dynamic Island / Floating Controller) without closing current app.
 */
class ScreenSharePromptActivity : ComponentActivity() {

    companion object {
        private const val TAG = "ScreenSharePrompt"

        fun start(context: Context) {
            val intent = Intent(context, ScreenSharePromptActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION
                )
            }
            context.startActivity(intent)
        }
    }

    private val mediaProjectionManager by lazy {
        getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            try {
                if (!JarvisConversationService.isServiceRunning()) {
                    JarvisConversationService.ensureElevatedScreenShareForeground(applicationContext)
                }
                val elevated = JarvisConversationService.elevateToMediaProjection()
                if (!elevated) {
                    com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logError(
                        action = "screen_share_elevate_warning",
                        detail = "elevateToMediaProjection returned false; retrying startForeground"
                    )
                    JarvisConversationService.ensureElevatedScreenShareForeground(applicationContext)
                }
                val projection = mediaProjectionManager.getMediaProjection(result.resultCode, result.data!!)
                if (projection == null) {
                    if (JarvisConversationService.isServiceRunning()) {
                        JarvisConversationService.demoteFromMediaProjection()
                    }
                    Toast.makeText(this, getString(com.jarvis.assistant.R.string.screen_share_failed_bn), Toast.LENGTH_SHORT).show()
                    finishAndRemoveTaskSafely()
                    return@registerForActivityResult
                }
                val metrics = DisplayMetrics()
                val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(metrics)

                val started = if (JarvisConversationService.isSessionOn.value) {
                    JarvisConversationService.startScreenCapture(projection, metrics)
                } else {
                    val scm = ScreenCaptureManager.getInstance()
                    if (scm.isScreenShareActive()) {
                        scm.stopCapture()
                    }
                    scm.onStoppedListener = {
                        JarvisConversationService.demoteFromMediaProjection()
                    }
                    scm.startCapture(projection, metrics) { frameBytes ->
                        JarvisConversationService.sendImmediateVideoFrame(frameBytes)
                    }
                }

                if (started) {
                    Toast.makeText(this, getString(com.jarvis.assistant.R.string.screen_share_activated_bn), Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, getString(com.jarvis.assistant.R.string.screen_share_failed_bn), Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error starting screen capture: ${e.message}", e)
                com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logError(
                    action = "screen_share_start_exception",
                    detail = e.message ?: "unknown"
                )
                Toast.makeText(this, "${getString(com.jarvis.assistant.R.string.screen_share_failed_bn)}: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        } else {
            Toast.makeText(this, getString(com.jarvis.assistant.R.string.screen_share_cancelled_bn), Toast.LENGTH_SHORT).show()
        }
        finishAndRemoveTaskSafely()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)

        try {
            // Android 14+ (API 34+): Do NOT call startForeground(MEDIA_PROJECTION) before RESULT_OK.
            // Launch the system MediaProjection consent dialog first; elevate immediately inside RESULT_OK.
            captureLauncher.launch(ScreenCaptureManager.createFullScreenCaptureIntent(mediaProjectionManager))
        } catch (e: Exception) {
            Log.e(TAG, "Failed launching capture intent", e)
            Toast.makeText(this, "${getString(com.jarvis.assistant.R.string.screen_share_failed_bn)}: ${e.message}", Toast.LENGTH_SHORT).show()
            finishAndRemoveTaskSafely()
        }
    }

    private fun finishAndRemoveTaskSafely() {
        try {
            finishAndRemoveTask()
        } catch (_: Exception) {
            finish()
        }
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
