package com.jarvis.assistant.teaching

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.jarvis.assistant.ui.theme.JarvisComposeTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Hosts a Jetpack Compose WindowManager overlay for system-wide teaching pointers,
 * highlights, and interactive quiz controls over Screen Share.
 */
object ComposeWindowOverlayHost {

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var composeView: ComposeView? = null
    @Volatile
    private var lifecycleHost: OverlayLifecycleOwner? = null
    @Volatile
    private var windowManagerRef: WindowManager? = null
    @Volatile
    private var touchScope: CoroutineScope? = null
    @Volatile
    private var layoutParamsRef: WindowManager.LayoutParams? = null

    fun show(context: Context): Boolean {
        if (!Settings.canDrawOverlays(context)) return false
        val appCtx = context.applicationContext

        val block = Runnable {
            if (composeView != null && composeView?.isAttachedToWindow == true) {
                return@Runnable
            }
            hideInternal()

            val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            windowManagerRef = wm
            val owner = OverlayLifecycleOwner().apply { onCreate() }
            lifecycleHost = owner

            val view = ComposeView(appCtx).apply {
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
                setViewTreeLifecycleOwner(owner)
                setViewTreeSavedStateRegistryOwner(owner)
                setViewTreeViewModelStoreOwner(owner)
                setContent {
                    val mode by TeachingOverlayCoordinator.surfaceMode.collectAsState()
                    JarvisComposeTheme(context = appCtx) {
                        PointerAndHighlightOverlay(
                            focusEngine = TeachingOverlayCoordinator.focusEngine,
                            highlightEngine = TeachingOverlayCoordinator.highlightEngine,
                            quizEngine = TeachingOverlayCoordinator.quizEngine,
                            surfaceMode = mode
                        )
                    }
                }
            }

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }

            runCatching {
                wm.addView(view, params)
                composeView = view
                layoutParamsRef = params
                owner.onResume()
                observeTouchability(wm, view, params)
            }.onFailure {
                hideInternal()
            }
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            block.run()
        } else {
            mainHandler.post(block)
        }
        return true
    }

    fun hide() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            hideInternal()
        } else {
            mainHandler.post { hideInternal() }
        }
    }

    private fun observeTouchability(
        wm: WindowManager,
        view: ComposeView,
        params: WindowManager.LayoutParams
    ) {
        touchScope?.cancel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        touchScope = scope
        scope.launch {
            TeachingOverlayCoordinator.quizEngine.state.collect { quizState ->
                val needsTouch = quizState !is QuizState.Idle
                val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                val nextFlags = if (needsTouch) {
                    baseFlags
                } else {
                    baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                }
                if (params.flags != nextFlags && view.isAttachedToWindow) {
                    params.flags = nextFlags
                    runCatching { wm.updateViewLayout(view, params) }
                }
            }
        }
    }

    private fun hideInternal() {
        touchScope?.cancel()
        touchScope = null
        val view = composeView
        val wm = windowManagerRef
        val owner = lifecycleHost
        composeView = null
        layoutParamsRef = null
        lifecycleHost = null

        owner?.onDestroy()
        if (view != null && wm != null) {
            runCatching { wm.removeViewImmediate(view) }
                .onFailure { runCatching { wm.removeView(view) } }
        }
    }

    private class OverlayLifecycleOwner :
        LifecycleOwner,
        SavedStateRegistryOwner,
        ViewModelStoreOwner {

        private val lifecycleRegistry = LifecycleRegistry(this)
        private val savedStateController = SavedStateRegistryController.create(this)
        override val viewModelStore = ViewModelStore()

        override val lifecycle: Lifecycle get() = lifecycleRegistry
        override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry

        fun onCreate() {
            savedStateController.performRestore(Bundle())
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        }

        fun onResume() {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }

        fun onDestroy() {
            if (lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            }
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
            viewModelStore.clear()
        }
    }
}
