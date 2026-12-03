package com.jarvis.assistant.automation.video.motion

import java.io.File
import java.io.Serializable
import java.util.Locale

enum class SfxCategory(val displayName: String) {
    UI_SOUNDS("UI Sounds"),
    CLICKS("Clicks"),
    NOTIFICATIONS("Notifications"),
    CINEMATIC_IMPACTS("Cinematic Impacts"),
    WHOOSHES("Whooshes"),
    RISERS("Risers"),
    DIGITAL_SOUNDS("Digital Sounds"),
    FUTURISTIC_SOUNDS("Futuristic Sounds"),
    MECHANICAL_SOUNDS("Mechanical Sounds"),
    ENVIRONMENTAL_SOUNDS("Environmental Sounds"),
    MOVEMENT_SOUNDS("Movement Sounds"),
    OBJECT_FOLEY("Object Foley"),
    TRANSITION_SOUNDS("Transition Sounds"),
    AMBIENT_TEXTURES("Ambient Textures")
}

data class SfxPreset(
    val id: String,
    val name: String,
    val category: SfxCategory,
    val baseKind: SfxKind,
    val durationMs: Long,
    val pitchMultiplier: Float,
    val intensity: Float,
    val description: String,
    val contextTags: List<String>,
    val compatibility: String = "44.1kHz PCM / AAC",
    val performanceCost: String = "Lightweight (<2ms DSP)"
) : Serializable

/**
 * Permanent 140-preset Sound Effects Library across 14 categories (10 distinct variations per category).
 * Zero APK bloat: synthesizes each preset deterministically on demand via SoundDesignEngine DSP
 * with pitch, envelope, duration, and intensity modulation.
 */
object SfxLibraryCatalog {

    private data class SeedSpec(
        val prefix: String,
        val category: SfxCategory,
        val baseKind: SfxKind,
        val defaultDurationMs: Long,
        val tags: List<String>,
        val names: List<String>
    )

    private val specs = listOf(
        SeedSpec(
            "sfx_ui", SfxCategory.UI_SOUNDS, SfxKind.UI_CLICK, 220L,
            listOf("ui", "hud", "button", "menu", "card", "panel"),
            listOf("Glass Tap", "Holo Select", "Soft Focus", "Tab Switch", "Card Flip", "Drawer Open", "Toggle On", "Toggle Off", "Slider Tick", "HUD Lock")
        ),
        SeedSpec(
            "sfx_clk", SfxCategory.CLICKS, SfxKind.MECHANICAL_CLICK, 180L,
            listOf("click", "key", "typewriter", "code", "terminal"),
            listOf("Crisp Tactile", "Keyboard Strike", "Switch Snap", "Relay Click", "Dial Notch", "Shutter Snap", "Pin Detent", "Precision Micro", "Studio Click", "Counter Tick")
        ),
        SeedSpec(
            "sfx_ntf", SfxCategory.NOTIFICATIONS, SfxKind.NOTIFICATION_CHIME, 650L,
            listOf("notification", "alert", "badge", "highlight", "metric"),
            listOf("Crystal Ping", "Warm Bell", "Success Chime", "Data Ready", "Sparkle Alert", "Glass Marimba", "Dual Harmonic", "Milestone Ding", "Soft Chime", "Beacon Tone")
        ),
        SeedSpec(
            "sfx_imp", SfxCategory.CINEMATIC_IMPACTS, SfxKind.CINEMATIC_IMPACT, 1150L,
            listOf("impact", "hook", "reveal", "hero", "title", "boom"),
            listOf("Sub Boom", "Deep Slam", "Brass Hit", "Trailer Thud", "Gravity Drop", "Titan Strike", "Dark Punch", "Anvil Reverb", "Pulse Impact", "Epic Reveal")
        ),
        SeedSpec(
            "sfx_whs", SfxCategory.WHOOSHES, SfxKind.WHOOSH, 680L,
            listOf("whoosh", "swipe", "holographic", "fast", "air", "slide"),
            listOf("Silky Air", "Fast Whip", "Holo Pass", "Deep Wind", "Jet Sweep", "Wide Pan", "Glass Whoosh", "Velvet Flyby", "Turbo Pass", "Soft Gust")
        ),
        SeedSpec(
            "sfx_rsr", SfxCategory.RISERS, SfxKind.RISER_BUILD, 1600L,
            listOf("riser", "build", "tension", "climax", "cta"),
            listOf("Synapse Riser", "Tension Swell", "Cyber Lift", "Shimmer Ascend", "Sub Climb", "Static Build", "Orbit Riser", "Crystal Uplifter", "Hyper Ramp", "Horizon Lift")
        ),
        SeedSpec(
            "sfx_dig", SfxCategory.DIGITAL_SOUNDS, SfxKind.DIGITAL_BEEP, 340L,
            listOf("digital", "data", "chart", "glitch", "code", "scan"),
            listOf("Telemetry Beep", "Packet Burst", "Bit Glitch", "Matrix Chirp", "Sync Tone", "Code Confirm", "Binary Pulse", "Pixel Chirp", "Signal Lock", "Checksum Ping")
        ),
        SeedSpec(
            "sfx_fut", SfxCategory.FUTURISTIC_SOUNDS, SfxKind.ELECTRONIC_PULSE, 760L,
            listOf("futuristic", "sci-fi", "ai", "hologram", "neural", "tech"),
            listOf("Hologram Boot", "Warp Shimmer", "Neural Link", "Plasma Hum", "Ion Charge", "Photon Ring", "Quantum Fold", "Laser Sweep", "Reactor Idle", "Core Ignition")
        ),
        SeedSpec(
            "sfx_mec", SfxCategory.MECHANICAL_SOUNDS, SfxKind.MECHANICAL_CLICK, 420L,
            listOf("mechanical", "servo", "gear", "robot", "hardware"),
            listOf("Servo Whir", "Latch Lock", "Piston Hiss", "Gear Meshing", "Shutter Close", "Gimbal Pan", "Armor Plate", "Aperture Spin", "Ratchet Turn", "Vault Seal")
        ),
        SeedSpec(
            "sfx_env", SfxCategory.ENVIRONMENTAL_SOUNDS, SfxKind.AMBIENT_HUM, 1800L,
            listOf("environment", "room", "wind", "atmosphere", "nature", "city"),
            listOf("Night Air", "Studio Room Tone", "Gentle Rain Wash", "Breeze Horizon", "Distant City", "Ocean Breath", "Forest Canopy", "Warm Static", "Cave Resonance", "Dawn Mist")
        ),
        SeedSpec(
            "sfx_mov", SfxCategory.MOVEMENT_SOUNDS, SfxKind.SWISH, 460L,
            listOf("movement", "motion", "gesture", "camera", "pan", "zoom"),
            listOf("Quick Step", "Camera Whip", "Cloth Brush", "Object Slide", "Tilt Swish", "Hand Wave", "Orbit Shift", "Focus Pull", "Step Pivot", "Motion Glide")
        ),
        SeedSpec(
            "sfx_fol", SfxCategory.OBJECT_FOLEY, SfxKind.UI_CLICK, 300L,
            listOf("foley", "paper", "glass", "metal", "wood", "pop"),
            listOf("Paper Turn", "Glass Clink", "Metal Tap", "Bubble Pop", "Card Drop", "Cork Pop", "Brush Stroke", "Switch Lever", "Coin Spin", "Pen Click")
        ),
        SeedSpec(
            "sfx_trn", SfxCategory.TRANSITION_SOUNDS, SfxKind.TRANSITION_SWELL, 620L,
            listOf("transition", "wipe", "morph", "dissolve", "cut"),
            listOf("Cross Swell", "Liquid Morph", "Mask Sweep", "Flash Cut", "Warp Transition", "Prism Flip", "Zoom Glide", "Vortex Pull", "Light Wipe", "Scene Bridge")
        ),
        SeedSpec(
            "sfx_amb", SfxCategory.AMBIENT_TEXTURES, SfxKind.AMBIENT_HUM, 2200L,
            listOf("ambient", "electronic", "pad", "drone", "bed", "underscore"),
            listOf("Cyber Pad", "Warm Analog Drone", "Deep Space Bed", "Subtle Pulse Bed", "Glass Pad", "Solar Shimmer", "Arctic Pad", "Minimal Texture", "Electric Fog", "Velvet Sub")
        )
    )

    val presets: List<SfxPreset> by lazy {
        specs.flatMap { spec ->
            spec.names.mapIndexed { idx, name ->
                val pitch = 0.72f + (idx * 0.065f)
                val dur = (spec.defaultDurationMs * (0.80f + (idx % 4) * 0.14f)).toLong().coerceIn(140L, 2800L)
                val intensity = (0.52f + (idx % 5) * 0.10f).coerceIn(0.35f, 0.98f)
                SfxPreset(
                    id = "${spec.prefix}_${idx + 1}",
                    name = name,
                    category = spec.category,
                    baseKind = spec.baseKind,
                    durationMs = dur,
                    pitchMultiplier = pitch,
                    intensity = intensity,
                    description = "${spec.category.displayName} preset with ${String.format(Locale.US, "%.2fx", pitch)} harmonic profile",
                    contextTags = spec.tags + name.lowercase(Locale.ROOT).split(' ')
                )
            }
        }
    }

    fun getById(id: String?): SfxPreset? = id?.let { target -> presets.firstOrNull { it.id == target } }

    fun getByCategory(category: SfxCategory): List<SfxPreset> = presets.filter { it.category == category }

    fun search(query: String, category: SfxCategory? = null): List<SfxPreset> {
        val q = query.trim().lowercase(Locale.ROOT)
        return presets.filter { preset ->
            (category == null || preset.category == category) &&
                (q.isBlank() || preset.name.lowercase(Locale.ROOT).contains(q) ||
                    preset.category.displayName.lowercase(Locale.ROOT).contains(q) ||
                    preset.contextTags.any { it.contains(q) })
        }
    }

    /**
     * Context-aware SFX selector: picks a meaningful sound matched to visual event & avoids recent repeats.
     */
    fun selectForSceneContext(
        scene: StoryboardScene,
        recentPresetIds: List<String> = emptyList()
    ): SfxPreset {
        val contextText = "${scene.sectionType} ${scene.title} ${scene.visualPrompt} ${scene.vectorOverlay.name} ${scene.particlePreset.name}".lowercase(Locale.ROOT)
        val desiredCategory = when {
            contextText.contains("hologram") || contextText.contains("hud") || contextText.contains("ai") || contextText.contains("neural") -> SfxCategory.FUTURISTIC_SOUNDS
            scene.sectionType == "HOOK" || contextText.contains("impact") || contextText.contains("reveal") -> SfxCategory.CINEMATIC_IMPACTS
            contextText.contains("chart") || contextText.contains("code") || contextText.contains("data") || contextText.contains("terminal") -> SfxCategory.DIGITAL_SOUNDS
            scene.transitionSpec.type in setOf(TransitionType15.WHIP_PAN, TransitionType15.LIGHT_SWEEP, TransitionType15.DIRECTIONAL_WIPE) -> SfxCategory.WHOOSHES
            scene.sectionType == "CTA" || scene.sectionType == "CONCLUSION" -> SfxCategory.RISERS
            contextText.contains("click") || contextText.contains("button") || contextText.contains("ui") -> SfxCategory.UI_SOUNDS
            else -> SfxCategory.TRANSITION_SOUNDS
        }

        val candidates = getByCategory(desiredCategory).filter { it.id !in recentPresetIds }.ifEmpty { getByCategory(desiredCategory) }
        val idx = kotlin.math.abs((scene.sceneId + scene.title).hashCode()) % candidates.size
        return candidates[idx]
    }

    /**
     * Synthesizes a pitch-modulated & intensity-scaled PCM WAV file for any preset ID.
     */
    fun synthesizePresetToWav(preset: SfxPreset, outputFile: File): Boolean {
        val rawSamples = SoundDesignEngine.synthesizeSfxSamples(preset.baseKind, preset.durationMs)
        if (rawSamples.isEmpty()) return false
        val modulated = modulatePitchAndGain(rawSamples, preset.pitchMultiplier, preset.intensity)
        outputFile.parentFile?.mkdirs()
        return SoundDesignEngine.writeWavFile(outputFile, modulated, SoundDesignEngine.SAMPLE_RATE)
    }

    internal fun modulatePitchAndGain(input: ShortArray, pitchMultiplier: Float, gain: Float): ShortArray {
        if (input.isEmpty()) return input
        val rate = pitchMultiplier.coerceIn(0.6f, 1.6f)
        val g = gain.coerceIn(0.2f, 1.25f)
        val outLen = ((input.size / rate).toInt()).coerceAtLeast(1)
        val out = ShortArray(outLen)
        for (i in 0 until outLen) {
            val pos = i * rate
            val i0 = pos.toInt().coerceIn(0, input.lastIndex)
            val i1 = (i0 + 1).coerceIn(0, input.lastIndex)
            val frac = pos - i0
            val sample = (input[i0] * (1f - frac) + input[i1] * frac) * g
            out[i] = sample.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }
}
