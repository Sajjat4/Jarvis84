package com.jarvis.assistant.ui.agent

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.Choreographer
import android.view.View
import android.view.animation.DecelerateInterpolator
import com.jarvis.assistant.automation.knowledge.LivingOrbState
import com.jarvis.assistant.automation.session.VoiceSessionState
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure state-driven visual profile controlling particle density, glow intensity,
 * coherent surface wave deformation, and Apple-inspired color harmony at 60 FPS.
 */
data class ParticleOrbStateSpec(
    val state: LivingOrbState,
    val particleDensity: Float,   // 0.0..1.0 fraction of active particles
    val glowIntensity: Float,     // 0.0..1.5 volumetric core/halo strength
    val deformationAmp: Float,    // 0.0..0.30 coherent 3D harmonic wave amplitude
    val rotationSpeed: Float,     // rad/sec
    val waveSpeed: Float,         // wave phase speed
    val primaryColor: Int,
    val secondaryColor: Int,
    val accentGoldColor: Int
) {
    companion object {
        fun forState(state: LivingOrbState): ParticleOrbStateSpec = when (state) {
            LivingOrbState.IDLE -> ParticleOrbStateSpec(
                state = state,
                particleDensity = 0.56f,
                glowIntensity = 0.45f,
                deformationAmp = 0.045f,
                rotationSpeed = 0.42f,
                waveSpeed = 1.15f,
                primaryColor = 0xFF60A5FA.toInt(),   // Apple Sapphire
                secondaryColor = 0xFF38BDF8.toInt(), // Glacial Cyan
                accentGoldColor = 0xFFFBBF24.toInt()
            )
            LivingOrbState.LISTENING -> ParticleOrbStateSpec(
                state = state,
                particleDensity = 0.78f,
                glowIntensity = 0.88f,
                deformationAmp = 0.115f,
                rotationSpeed = 0.82f,
                waveSpeed = 2.05f,
                primaryColor = 0xFF38BDF8.toInt(),   // Electric Apple Sky
                secondaryColor = 0xFF34D399.toInt(), // Precision Mint
                accentGoldColor = 0xFFFCD34D.toInt()
            )
            LivingOrbState.PROCESSING -> ParticleOrbStateSpec(
                state = state,
                particleDensity = 0.94f,
                glowIntensity = 1.02f,
                deformationAmp = 0.165f,
                rotationSpeed = 1.38f,
                waveSpeed = 2.85f,
                primaryColor = 0xFF818CF8.toInt(),   // Apple Intelligence Iris
                secondaryColor = 0xFFA78BFA.toInt(), // Soft Violet
                accentGoldColor = 0xFFFBBF24.toInt()
            )
            LivingOrbState.SEARCHING -> ParticleOrbStateSpec(
                state = state,
                particleDensity = 0.98f,
                glowIntensity = 1.10f,
                deformationAmp = 0.155f,
                rotationSpeed = 1.48f,
                waveSpeed = 2.75f,
                primaryColor = 0xFF22D3EE.toInt(),   // Hyper Cyan
                secondaryColor = 0xFF60A5FA.toInt(), // Azure Blue
                accentGoldColor = 0xFFF59E0B.toInt()
            )
            LivingOrbState.SPEAKING -> ParticleOrbStateSpec(
                state = state,
                particleDensity = 1.00f,
                glowIntensity = 1.24f,
                deformationAmp = 0.215f,
                rotationSpeed = 1.12f,
                waveSpeed = 3.15f,
                primaryColor = 0xFFFBBF24.toInt(),   // Champagne Gold
                secondaryColor = 0xFF38BDF8.toInt(), // Pearl Sky
                accentGoldColor = 0xFFFDE68A.toInt()
            )
            LivingOrbState.INTERRUPTED -> ParticleOrbStateSpec(
                state = state,
                particleDensity = 0.96f,
                glowIntensity = 1.25f,
                deformationAmp = 0.24f,
                rotationSpeed = 1.65f,
                waveSpeed = 3.80f,
                primaryColor = 0xFFFB7185.toInt(),   // Apple Rose
                secondaryColor = 0xFFFBBF24.toInt(), // Warm Amber
                accentGoldColor = 0xFFFFFBEB.toInt()
            )
            LivingOrbState.ERROR -> ParticleOrbStateSpec(
                state = state,
                particleDensity = 0.72f,
                glowIntensity = 0.80f,
                deformationAmp = 0.085f,
                rotationSpeed = 0.90f,
                waveSpeed = 2.20f,
                primaryColor = 0xFFEF4444.toInt(),
                secondaryColor = 0xFFF97316.toInt(),
                accentGoldColor = 0xFFFCA5A5.toInt()
            )
            LivingOrbState.PAUSED -> ParticleOrbStateSpec(
                state = state,
                particleDensity = 0.40f,
                glowIntensity = 0.24f,
                deformationAmp = 0.018f,
                rotationSpeed = 0.16f,
                waveSpeed = 0.55f,
                primaryColor = 0xFF64748B.toInt(),
                secondaryColor = 0xFF94A3B8.toInt(),
                accentGoldColor = 0xFFCBD5E1.toInt()
            )
        }
    }
}

/**
 * Pure-Kotlin, thread-safe Fibonacci sphere & harmonic wave simulation core.
 * Decouples 60 FPS particle physics from Android Canvas/View APIs so both
 * [ParticleOrbView] and [ParticleOrbSurfaceView] share identical zero-allocation math.
 */
internal class ParticleOrbSimulation {

    companion object {
        internal const val TOTAL_PARTICLES = 220
        internal const val SPARK_COUNT = 28
        private const val GOLDEN_ANGLE = 2.3999632f
        internal const val SPECTRAL_CYAN = 0xFF22D3EE.toInt()
        internal const val SPECTRAL_VIOLET = 0xFF818CF8.toInt()

        internal fun blendRgb(c1: Int, c2: Int, ratio: Float): Int {
            val t = ratio.coerceIn(0f, 1f)
            val r1 = (c1 ushr 16) and 0xFF
            val g1 = (c1 ushr 8) and 0xFF
            val b1 = c1 and 0xFF
            val r2 = (c2 ushr 16) and 0xFF
            val g2 = (c2 ushr 8) and 0xFF
            val b2 = c2 and 0xFF
            val r = (r1 + (r2 - r1) * t).toInt().coerceIn(0, 255)
            val g = (g1 + (g2 - g1) * t).toInt().coerceIn(0, 255)
            val b = (b1 + (b2 - b1) * t).toInt().coerceIn(0, 255)
            return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        internal fun withAlpha(argb: Int, alpha: Int): Int =
            ((alpha.coerceIn(0, 255)) shl 24) or (argb and 0x00FFFFFF)
    }

    val baseX = FloatArray(TOTAL_PARTICLES)
    val baseY = FloatArray(TOTAL_PARTICLES)
    val baseZ = FloatArray(TOTAL_PARTICLES)
    val baseRadius = FloatArray(TOTAL_PARTICLES)
    val particleOrder = FloatArray(TOTAL_PARTICLES)
    val particleSeed = FloatArray(TOTAL_PARTICLES)

    val sparkX = FloatArray(SPARK_COUNT)
    val sparkY = FloatArray(SPARK_COUNT)
    val sparkZ = FloatArray(SPARK_COUNT)
    val sparkSeed = FloatArray(SPARK_COUNT)

    @Volatile var targetSpec: ParticleOrbStateSpec = ParticleOrbStateSpec.forState(LivingOrbState.IDLE)
        private set
    var curDensity = targetSpec.particleDensity
        private set
    var curGlow = targetSpec.glowIntensity
        private set
    var curDeform = targetSpec.deformationAmp
        private set
    var curRotSpeed = targetSpec.rotationSpeed
        private set
    var curWaveSpeed = targetSpec.waveSpeed
        private set

    var curPrimaryColor = targetSpec.primaryColor
        private set
    var curSecondaryColor = targetSpec.secondaryColor
        private set
    var curGoldColor = targetSpec.accentGoldColor
        private set

    @Volatile private var targetAudioLevel = 0f
    var smoothedAudio = 0f
        private set
    @Volatile private var targetBassLevel = 0f
    var smoothedBass = 0f
        private set
    @Volatile private var targetHighLevel = 0f
    var smoothedHigh = 0f
        private set

    var orbYaw = 0f
        private set
    var wavePhase = 0f
        private set
    @Volatile var rippleProgress = 1f
        private set
    @Volatile private var pendingSpinBoost = 0f

    @Volatile var reduceMotion: Boolean = false

    init {
        for (i in 0 until TOTAL_PARTICLES) {
            val isInnerCore = i >= (TOTAL_PARTICLES * 0.78f).toInt()
            val t = (i + 0.5f) / TOTAL_PARTICLES
            val y = 1f - 2f * t
            val ringR = sqrt(max(0f, 1f - y * y))
            val theta = i * GOLDEN_ANGLE
            baseX[i] = cos(theta) * ringR
            baseY[i] = y
            baseZ[i] = sin(theta) * ringR
            baseRadius[i] = if (isInnerCore) 0.44f + (i % 7) * 0.055f else 0.90f + (i % 5) * 0.025f
            particleOrder[i] = i.toFloat() / TOTAL_PARTICLES.toFloat()
            particleSeed[i] = ((i * 0.618034f) % 1f)
        }
        for (i in 0 until SPARK_COUNT) {
            val t = (i + 0.5f) / SPARK_COUNT
            val y = 1f - 2f * t
            val ringR = sqrt(max(0f, 1f - y * y))
            val theta = i * GOLDEN_ANGLE + 0.4f
            sparkX[i] = cos(theta) * ringR
            sparkY[i] = y
            sparkZ[i] = sin(theta) * ringR
            sparkSeed[i] = ((i * 0.381966f) % 1f)
        }
    }

    fun setOrbState(state: LivingOrbState): Boolean {
        if (targetSpec.state == state) return false
        targetSpec = ParticleOrbStateSpec.forState(state)
        if (state == LivingOrbState.INTERRUPTED || state == LivingOrbState.SPEAKING || state == LivingOrbState.LISTENING) {
            rippleProgress = 0f
        }
        return true
    }

    fun updateAudioSpectrum(amp: Float, bass: Float, high: Float) {
        targetAudioLevel = amp.coerceIn(0f, 1f)
        targetBassLevel = bass.coerceIn(0f, 1f)
        targetHighLevel = high.coerceIn(0f, 1f)
    }

    fun triggerRippleWave() {
        rippleProgress = 0f
    }

    fun addSpinBoost(deltaRad: Float) {
        pendingSpinBoost += deltaRad
    }

    fun step(dt: Float) {
        val spec = targetSpec
        val lerpK = 1f - exp(-dt * 6.5f)
        curDensity += (spec.particleDensity - curDensity) * lerpK
        curGlow += (spec.glowIntensity - curGlow) * lerpK
        curDeform += (spec.deformationAmp - curDeform) * lerpK
        curRotSpeed += (spec.rotationSpeed - curRotSpeed) * lerpK
        curWaveSpeed += (spec.waveSpeed - curWaveSpeed) * lerpK

        curPrimaryColor = blendRgb(curPrimaryColor, spec.primaryColor, lerpK)
        curSecondaryColor = blendRgb(curSecondaryColor, spec.secondaryColor, lerpK)
        curGoldColor = blendRgb(curGoldColor, spec.accentGoldColor, lerpK)

        val audioTarget = targetAudioLevel
        val audioK = 1f - exp(-dt * if (audioTarget > smoothedAudio) 16f else 6f)
        smoothedAudio += (audioTarget - smoothedAudio) * audioK
        smoothedBass += (targetBassLevel - smoothedBass) * audioK
        smoothedHigh += (targetHighLevel - smoothedHigh) * audioK

        if (!reduceMotion) {
            val boost = pendingSpinBoost
            if (boost != 0f) {
                orbYaw += boost
                pendingSpinBoost = 0f
            }
            orbYaw += dt * curRotSpeed
            wavePhase += dt * (curWaveSpeed + smoothedAudio * 2.1f)
        } else {
            pendingSpinBoost = 0f
        }

        if (rippleProgress < 1f) {
            rippleProgress = (rippleProgress + dt * 1.9f).coerceAtMost(1f)
        }
    }
}

/**
 * Thread-safe, zero-allocation 3D Fibonacci Particle & Electric Spark renderer.
 * Shared by both [ParticleOrbView] (hardware-accelerated View layer) and
 * [ParticleOrbSurfaceView] (off-UI-thread SurfaceView with lockHardwareCanvas).
 */
internal class ParticleOrbRenderer {

    private val sim = ParticleOrbSimulation()

    var reduceMotion: Boolean
        get() = sim.reduceMotion
        set(value) {
            sim.reduceMotion = value
        }

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    private var cachedCx = -1f
    private var cachedCy = -1f
    private var cachedGlowRadius = -1f
    private var cachedGlowColor = 0
    private var cachedSecondaryColor = 0
    private var cachedGlowShader: RadialGradient? = null

    fun setOrbState(state: LivingOrbState): Boolean = sim.setOrbState(state)

    fun updateAudioSpectrum(amp: Float, bass: Float, high: Float) =
        sim.updateAudioSpectrum(amp, bass, high)

    fun triggerRippleWave() = sim.triggerRippleWave()

    fun addSpinBoost(deltaRad: Float) = sim.addSpinBoost(deltaRad)

    fun getCurrentDensity(): Float = sim.curDensity
    fun getCurrentGlow(): Float = sim.curGlow
    fun getCurrentDeformation(): Float = sim.curDeform

    fun step(dt: Float) = sim.step(dt)

    fun render(canvas: Canvas, w: Float, h: Float) {
        if (w <= 0f || h <= 0f) return

        val cx = w * 0.5f
        val cy = h * 0.5f
        val smoothedAudio = sim.smoothedAudio
        val smoothedBass = sim.smoothedBass
        val smoothedHigh = sim.smoothedHigh
        val curGlow = sim.curGlow
        val curDensity = sim.curDensity
        val curDeform = sim.curDeform
        val curPrimaryColor = sim.curPrimaryColor
        val curSecondaryColor = sim.curSecondaryColor
        val curGoldColor = sim.curGoldColor
        val orbYaw = sim.orbYaw
        val wavePhase = sim.wavePhase

        val baseOrbRadius = min(w, h) * 0.36f * (1f + smoothedAudio * 0.08f)

        val glowRadius = baseOrbRadius * (1.28f + curGlow * 0.28f)
        if (cachedGlowShader == null ||
            cachedCx != cx || cachedCy != cy ||
            kotlin.math.abs(cachedGlowRadius - glowRadius) > 0.5f ||
            cachedGlowColor != curPrimaryColor || cachedSecondaryColor != curSecondaryColor
        ) {
            cachedCx = cx
            cachedCy = cy
            cachedGlowRadius = glowRadius
            cachedGlowColor = curPrimaryColor
            cachedSecondaryColor = curSecondaryColor
            val coreA = ParticleOrbSimulation.withAlpha(curPrimaryColor, (110 * curGlow.coerceIn(0.2f, 1.3f)).toInt().coerceIn(18, 165))
            val midA = ParticleOrbSimulation.withAlpha(curSecondaryColor, (48 * curGlow.coerceIn(0.2f, 1.3f)).toInt().coerceIn(8, 88))
            cachedGlowShader = RadialGradient(
                cx, cy, max(1f, glowRadius),
                intArrayOf(coreA, midA, Color.TRANSPARENT),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        glowPaint.shader = cachedGlowShader
        canvas.drawCircle(cx, cy, glowRadius, glowPaint)

        val rip = sim.rippleProgress
        if (rip < 1f && !sim.reduceMotion) {
            val r = baseOrbRadius * (0.95f + rip * 0.85f)
            val alpha = ((1f - rip) * 190f).toInt().coerceIn(0, 255)
            ripplePaint.color = ParticleOrbSimulation.withAlpha(curGoldColor, alpha)
            ripplePaint.strokeWidth = max(1.2f, min(w, h) * 0.032f * (1f - rip * 0.5f))
            canvas.drawCircle(cx, cy, r, ripplePaint)
        }

        val cosY = cos(orbYaw)
        val sinY = sin(orbYaw)
        val tiltX = 0.24f
        val cosX = cos(tiltX)
        val sinX = sin(tiltX)

        val effDeform = if (sim.reduceMotion) 0f else curDeform + smoothedAudio * 0.22f
        val dotBaseSize = max(0.85f, min(w, h) * 0.022f)
        val specState = sim.targetSpec.state

        for (i in 0 until ParticleOrbSimulation.TOTAL_PARTICLES) {
            val densityGate = ((curDensity - sim.particleOrder[i]) * 5.0f).coerceIn(0f, 1f)
            if (densityGate <= 0.02f) continue

            val bx = sim.baseX[i]
            val by = sim.baseY[i]
            val bz = sim.baseZ[i]

            val bassMorph = sin(bx * 1.8f + wavePhase * 0.7f) * cos(bz * 1.7f - wavePhase * 0.55f) * smoothedBass * 0.16f
            val w1 = sin(bx * 3.1f + wavePhase) * cos(by * 2.9f - wavePhase * 0.78f)
            val w2 = sin(by * 3.7f - wavePhase * 1.35f + bz * 2.4f) * (0.6f + smoothedHigh * 0.45f)
            val r = sim.baseRadius[i] * (1f + bassMorph + (w1 + w2) * effDeform)

            val rx = (bx * cosY + bz * sinY) * r
            val rzTmp = (-bx * sinY + bz * cosY) * r
            val ry = (by * cosX - rzTmp * sinX) * r
            val rz = (by * sinX + rzTmp * cosX) * r

            val depthScale = 2.6f / (2.6f - rz * 0.72f)
            val px = cx + rx * baseOrbRadius * depthScale
            val py = cy + ry * baseOrbRadius * depthScale

            val depthNorm = ((rz + 1f) * 0.5f).coerceIn(0f, 1f)
            val seed = sim.particleSeed[i]
            val spectralMix = (0.5f + 0.5f * sin(wavePhase * 0.55f + seed * 4.5f)).coerceIn(0f, 1f)
            val colorMix = (0.5f + 0.5f * by + 0.25f * w1).coerceIn(0f, 1f)
            var ptColor = ParticleOrbSimulation.blendRgb(curPrimaryColor, curSecondaryColor, colorMix)
            ptColor = ParticleOrbSimulation.blendRgb(
                ptColor,
                if (seed > 0.5f) ParticleOrbSimulation.SPECTRAL_CYAN else ParticleOrbSimulation.SPECTRAL_VIOLET,
                spectralMix * 0.35f
            )
            if (specState == LivingOrbState.SPEAKING || smoothedAudio > 0.16f || seed > 0.86f) {
                val goldRatio = ((0.28f + 0.48f * smoothedAudio) * (0.4f + 0.6f * seed)).coerceIn(0f, 0.85f)
                ptColor = ParticleOrbSimulation.blendRgb(ptColor, curGoldColor, goldRatio)
            }

            val alpha = ((0.26f + 0.74f * depthNorm) * densityGate * curGlow.coerceIn(0.50f, 1.20f) * 255f)
                .toInt()
                .coerceIn(14, 255)
            particlePaint.color = ParticleOrbSimulation.withAlpha(ptColor, alpha)
            val radiusPx = dotBaseSize * (0.68f + 0.66f * depthNorm) * (1f + smoothedAudio * 0.25f)
            canvas.drawCircle(px, py, radiusPx, particlePaint)
        }

        if (!sim.reduceMotion && curDensity > 0.35f) {
            for (s in 0 until ParticleOrbSimulation.SPARK_COUNT) {
                val seed = sim.sparkSeed[s]
                val flicker = (0.5f + 0.5f * sin(wavePhase * 3.4f + seed * 19.0f))
                if (flicker < 0.35f) continue
                val angle = orbYaw * (1.25f + seed * 0.6f) + seed * 6.283f
                val cA = cos(angle)
                val sA = sin(angle)
                val sx = sim.sparkX[s]
                val sy = sim.sparkY[s]
                val sz = sim.sparkZ[s]
                val orbitR = 1.03f + 0.16f * seed + 0.08f * smoothedAudio
                val rx = (sx * cA + sz * sA) * orbitR
                val rz = (-sx * sA + sz * cA) * orbitR
                val ry = (sy + 0.06f * sin(wavePhase * 2.2f + seed * 10f)) * orbitR
                val depthScale = 2.6f / (2.6f - rz * 0.72f)
                val px = cx + rx * baseOrbRadius * depthScale
                val py = cy + ry * baseOrbRadius * depthScale
                val sparkColor = ParticleOrbSimulation.blendRgb(
                    ParticleOrbSimulation.SPECTRAL_CYAN,
                    curGoldColor,
                    if (seed > 0.45f) flicker * 0.85f else 0.25f
                )
                val sAlpha = (flicker * curGlow.coerceIn(0.45f, 1.25f) * 220f).toInt().coerceIn(20, 245)
                particlePaint.color = ParticleOrbSimulation.withAlpha(sparkColor, sAlpha)
                canvas.drawCircle(px, py, dotBaseSize * (0.55f + 0.65f * flicker), particlePaint)
            }
        }
    }
}

/**
 * Hardware-accelerated 60 FPS 3D Particle Orb engine for JARVIS's Voice Controller.
 * Driven by [Choreographer.FrameCallback] with frame-rate-independent dt interpolation,
 * Fibonacci-sphere 3D coordinates, coherent harmonic surface wave deformation, and zero per-frame allocations.
 */
class ParticleOrbView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), Choreographer.FrameCallback {

    private val renderer = ParticleOrbRenderer()
    private var lastFrameNanos = 0L
    private var isLoopRunning = false
    private var spinAnimator: ValueAnimator? = null

    var reduceMotion: Boolean
        get() = renderer.reduceMotion
        set(value) {
            renderer.reduceMotion = value
            if (!isLoopRunning) invalidate()
        }

    init {
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    fun setOrbState(state: LivingOrbState) {
        if (renderer.setOrbState(state) && !isLoopRunning) {
            invalidate()
        }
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
        if (!isLoopRunning) invalidate()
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

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startLoop()
    }

    override fun onDetachedFromWindow() {
        stopLoop()
        spinAnimator?.cancel()
        spinAnimator = null
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && windowVisibility == VISIBLE && isAttachedToWindow) {
            startLoop()
        } else {
            stopLoop()
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE && this.visibility == VISIBLE && isAttachedToWindow) {
            startLoop()
        } else {
            stopLoop()
        }
    }

    private fun startLoop() {
        if (isLoopRunning || !isAttachedToWindow || visibility != VISIBLE || windowVisibility != VISIBLE) return
        isLoopRunning = true
        lastFrameNanos = 0L
        Choreographer.getInstance().postFrameCallback(this)
    }

    private fun stopLoop() {
        isLoopRunning = false
        Choreographer.getInstance().removeFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!isLoopRunning) return
        val dt = if (lastFrameNanos == 0L) {
            1f / 60f
        } else {
            ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
        }
        lastFrameNanos = frameTimeNanos

        stepSimulation(dt)
        invalidate()
        Choreographer.getInstance().postFrameCallback(this)
    }

    internal fun stepSimulation(dt: Float) {
        renderer.step(dt)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        renderer.render(canvas, width.toFloat(), height.toFloat())
    }
}
