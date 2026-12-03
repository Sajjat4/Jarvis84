package com.jarvis.assistant.ui.agent

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.AttributeSet
import android.view.Choreographer
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.animation.DecelerateInterpolator
import com.jarvis.assistant.automation.knowledge.LivingOrbState
import com.jarvis.assistant.automation.session.VoiceSessionState
import kotlin.math.PI

/**
 * Dedicated off-UI-thread hardware-accelerated [SurfaceView] particle orb renderer.
 * Draws onto a hardware Canvas (`lockHardwareCanvas`) driven by [Choreographer] on a dedicated
 * [HandlerThread], isolating 60 FPS particle physics from main UI thread layout/measure pressure
 * during high-frequency voice telemetry bursts.
 */
class ParticleOrbSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : SurfaceView(context, attrs, defStyleAttr), SurfaceHolder.Callback {

    private val renderer = ParticleOrbRenderer()
    private val threadLock = Any()

    private var renderThread: HandlerThread? = null
    private var renderHandler: Handler? = null
    private var renderChoreographer: Choreographer? = null

    @Volatile private var surfaceReady = false
    @Volatile private var renderActive = false
    @Volatile private var surfaceWidth = 0
    @Volatile private var surfaceHeight = 0

    private var lastFrameNanos = 0L
    private var spinAnimator: ValueAnimator? = null

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!renderActive || !surfaceReady) return
            val dt = if (lastFrameNanos == 0L) {
                1f / 60f
            } else {
                ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
            }
            lastFrameNanos = frameTimeNanos

            renderer.step(dt)
            drawToSurface(surfaceWidth, surfaceHeight)

            if (renderActive && surfaceReady) {
                renderChoreographer?.postFrameCallback(this)
            }
        }
    }

    var reduceMotion: Boolean
        get() = renderer.reduceMotion
        set(value) {
            renderer.reduceMotion = value
        }

    init {
        setZOrderMediaOverlay(true)
        holder.setFormat(PixelFormat.TRANSLUCENT)
        holder.addCallback(this)
    }

    fun setOrbState(state: LivingOrbState) {
        renderer.setOrbState(state)
    }

    fun setVoiceSessionState(voiceState: VoiceSessionState) {
        val mapped = when (voiceState) {
            VoiceSessionState.IDLE, VoiceSessionState.ENDED -> LivingOrbState.IDLE
            VoiceSessionState.LISTENING -> LivingOrbState.LISTENING
            VoiceSessionState.CONNECTING, VoiceSessionState.ACKNOWLEDGING, VoiceSessionState.THINKING -> LivingOrbState.PROCESSING
            VoiceSessionState.SPEAKING -> LivingOrbState.SPEAKING
            VoiceSessionState.PAUSED -> LivingOrbState.PAUSED
        }
        setOrbState(mapped)
    }

    fun updateAudioLevel(level: Float) {
        val clamped = level.coerceIn(0f, 1f)
        updateAudioSpectrum(clamped, clamped * 0.85f, clamped * 0.70f)
    }

    fun updateAudioSpectrum(amp: Float, bass: Float, high: Float) {
        renderer.updateAudioSpectrum(amp, bass, high)
    }

    fun triggerRippleWave() {
        renderer.triggerRippleWave()
    }

    fun triggerSpin360() {
        if (reduceMotion) return
        spinAnimator?.cancel()
        spinAnimator = ValueAnimator.ofFloat(0f, (2f * PI).toFloat()).apply {
            duration = 460L
            interpolator = DecelerateInterpolator(1.6f)
            var lastVal = 0f
            addUpdateListener { va ->
                val v = va.animatedValue as Float
                renderer.addSpinBoost(v - lastVal)
                lastVal = v
            }
            start()
        }
    }

    fun getCurrentDensity(): Float = renderer.getCurrentDensity()
    fun getCurrentGlow(): Float = renderer.getCurrentGlow()
    fun getCurrentDeformation(): Float = renderer.getCurrentDeformation()
    fun isRenderThreadActive(): Boolean = renderActive && renderThread?.isAlive == true

    internal fun stepSimulation(dt: Float) {
        renderer.step(dt)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        val r = holder.surfaceFrame
        surfaceWidth = r.width().coerceAtLeast(width)
        surfaceHeight = r.height().coerceAtLeast(height)
        startRenderLoop()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surfaceWidth = width
        surfaceHeight = height
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        stopRenderLoop()
    }

    override fun onVisibilityChanged(changedView: android.view.View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && windowVisibility == VISIBLE && surfaceReady) {
            startRenderLoop()
        } else {
            pauseRenderLoop()
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE && this.visibility == VISIBLE && surfaceReady) {
            startRenderLoop()
        } else {
            pauseRenderLoop()
        }
    }

    override fun onDetachedFromWindow() {
        spinAnimator?.cancel()
        spinAnimator = null
        stopRenderLoop()
        super.onDetachedFromWindow()
    }

    private fun startRenderLoop() {
        if (!surfaceReady || visibility != VISIBLE || windowVisibility != VISIBLE) return
        synchronized(threadLock) {
            val thread = renderThread?.takeIf { it.isAlive } ?: HandlerThread(
                "ParticleOrbSurfaceThread",
                Process.THREAD_PRIORITY_DISPLAY
            ).also {
                it.start()
                renderThread = it
                renderHandler = Handler(it.looper)
            }
            val handler = renderHandler ?: return
            if (renderActive) return
            renderActive = true
            handler.post {
                if (!renderActive || !surfaceReady || !thread.isAlive) return@post
                lastFrameNanos = 0L
                val choreographer = renderChoreographer ?: Choreographer.getInstance().also {
                    renderChoreographer = it
                }
                choreographer.removeFrameCallback(frameCallback)
                choreographer.postFrameCallback(frameCallback)
            }
        }
    }

    private fun pauseRenderLoop() {
        synchronized(threadLock) {
            renderActive = false
            renderHandler?.post {
                renderChoreographer?.removeFrameCallback(frameCallback)
            }
        }
    }

    private fun stopRenderLoop() {
        synchronized(threadLock) {
            renderActive = false
            val handler = renderHandler
            val thread = renderThread
            renderHandler = null
            renderThread = null
            handler?.post {
                renderChoreographer?.removeFrameCallback(frameCallback)
                renderChoreographer = null
                thread?.quitSafely()
            } ?: thread?.quitSafely()
        }
    }

    private fun drawToSurface(w: Int, h: Int) {
        if (!surfaceReady || w <= 0 || h <= 0) return
        val hldr = holder
        val canvas = try {
            hldr.lockHardwareCanvas()
        } catch (_: Throwable) {
            try {
                hldr.lockCanvas()
            } catch (_: Throwable) {
                null
            }
        } ?: return

        try {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            renderer.render(canvas, w.toFloat(), h.toFloat())
        } finally {
            try {
                hldr.unlockCanvasAndPost(canvas)
            } catch (_: Throwable) {
            }
        }
    }
}
