package com.jarvis.assistant.automation.video.motion

import java.io.Serializable
import java.util.Locale

enum class VfxCategory(val displayName: String) {
    GLOW("Glow"),
    BLOOM("Bloom"),
    LENS_FLARE("Lens Flare"),
    LIGHT_SWEEP("Light Sweep"),
    PARTICLE_BURST("Particle Burst"),
    DUST("Dust"),
    SPARKS("Sparks"),
    SMOKE("Smoke"),
    GLITCH("Glitch"),
    RGB_SPLIT("RGB Split"),
    MOTION_BLUR("Motion Blur"),
    ZOOM_BLUR("Zoom Blur"),
    DISTORTION("Distortion"),
    PARALLAX("Parallax"),
    VIGNETTE("Vignette"),
    FILM_GRAIN("Film Grain"),
    MASK_EFFECTS("Mask Effects"),
    TEXT_EFFECTS("Text Effects"),
    HUD_EFFECTS("HUD Effects"),
    TRANSITIONS("Transitions")
}

data class VfxPreset(
    val id: String,
    val name: String,
    val category: VfxCategory,
    val baseEffect: VisualEffectType,
    val defaultDurationMs: Long,
    val defaultIntensity: Float,
    val accentColorHex: String,
    val blendMode: LayerBlendMode,
    val description: String,
    val compatibility: String = "Canvas Hardware / MediaCodec",
    val performanceRequirement: String = "Low (<1.5ms/frame)"
) : Serializable

/**
 * Permanent 140-preset Visual Effects Library across 20 categories (7 variations per category).
 * Purely procedural Canvas/Shader/ColorMatrix parameters with zero bundled video bloat.
 */
object VfxLibraryCatalog {

    private data class VfxSeed(
        val prefix: String,
        val category: VfxCategory,
        val baseEffect: VisualEffectType,
        val blendMode: LayerBlendMode,
        val colors: List<String>,
        val names: List<String>
    )

    private val seeds = listOf(
        VfxSeed("vfx_glow", VfxCategory.GLOW, VisualEffectType.GLOW_NEON, LayerBlendMode.ADDITIVE_GLOW,
            listOf("#00F0FF", "#A855F7", "#10B981"),
            listOf("Neon Aura", "Cyan Halo", "Violet Core", "Emerald Edge", "Solar Rim", "Laser Bloom", "Soft Ambient Glow")),
        VfxSeed("vfx_blm", VfxCategory.BLOOM, VisualEffectType.BLOOM, LayerBlendMode.SCREEN,
            listOf("#38BDF8", "#F472B6", "#FBBF24"),
            listOf("Dream Bloom", "Anamorphic Wash", "Golden Haze", "Studio Highlight", "Prism Bloom", "Soft Satin", "Starlight Bloom")),
        VfxSeed("vfx_flr", VfxCategory.LENS_FLARE, VisualEffectType.LENS_FLARE, LayerBlendMode.ADDITIVE_GLOW,
            listOf("#F59E0B", "#00F0FF", "#FFFFFF"),
            listOf("Cinema Flare", "Blue Streak", "Amber Glint", "Edge Optical Flare", "Diamond Sunburst", "Diagonal Streak", "Micro Spark Flare")),
        VfxSeed("vfx_swp", VfxCategory.LIGHT_SWEEP, VisualEffectType.LIGHT_RAYS, LayerBlendMode.SCREEN,
            listOf("#FFFFFF", "#38BDF8", "#34D399"),
            listOf("Diagonal Sheen", "Metallic Glint", "Left-Right Ray", "Vertical Scan Beam", "Glass Reflection", "Hero Shimmer", "Holo Bar Sweep")),
        VfxSeed("vfx_pbr", VfxCategory.PARTICLE_BURST, VisualEffectType.BLOOM, LayerBlendMode.ADDITIVE_GLOW,
            listOf("#F59E0B", "#EC4899", "#00F0FF"),
            listOf("Confetti Nova", "Shockwave Sparks", "Kinetic Burst", "Radial Glitter", "Orbital Spray", "Impact Embers", "Celebration Scatter")),
        VfxSeed("vfx_dst", VfxCategory.DUST, VisualEffectType.FILM_GRAIN, LayerBlendMode.SCREEN,
            listOf("#CBD5E1", "#94A3B8", "#FDE68A"),
            listOf("Floating Motes", "Studio Dust", "Golden Pollen", "Atmospheric Specks", "Projector Float", "Windblown Grit", "Soft Mist Grain")),
        VfxSeed("vfx_spk", VfxCategory.SPARKS, VisualEffectType.LENS_FLARE, LayerBlendMode.ADDITIVE_GLOW,
            listOf("#F97316", "#FACC15", "#00F0FF"),
            listOf("Welding Arc", "Cyber Sparks", "Rising Embers", "Static Crackles", "Neon Droplets", "Turbo Trail", "Lightning Flecks")),
        VfxSeed("vfx_smk", VfxCategory.SMOKE, VisualEffectType.GAUSSIAN_SOFT, LayerBlendMode.SOFT_OVERLAY,
            listOf("#475569", "#334155", "#0EA5E9"),
            listOf("Low Fog Drift", "Cyber Vapor", "Soft Cloud Wipe", "Ink Diffusion", "Cool Steam", "Stage Haze", "Shadow Wisps")),
        VfxSeed("vfx_glt", VfxCategory.GLITCH, VisualEffectType.SCANLINES, LayerBlendMode.SCREEN,
            listOf("#FF007F", "#00F0FF", "#22C55E"),
            listOf("Digital Tear", "VHS Tracking", "Block Jitter", "Signal Drop", "Cyber Stutter", "Scan Slice", "Matrix Corrupt")),
        VfxSeed("vfx_rgb", VfxCategory.RGB_SPLIT, VisualEffectType.RGB_SPLIT, LayerBlendMode.SCREEN,
            listOf("#EF4444", "#22C55E", "#3B82F6"),
            listOf("Chromatic Pop", "Edge Prism", "Impact Fringe", "3D Anaglyph", "High-Speed Split", "Pulse Aberration", "Optic Offset")),
        VfxSeed("vfx_mbl", VfxCategory.MOTION_BLUR, VisualEffectType.MOTION_BLUR, LayerBlendMode.NORMAL,
            listOf("#94A3B8", "#38BDF8", "#FFFFFF"),
            listOf("Whip Smear", "Directional Ghost", "Shutter 180", "Velocity Streak", "Pan Blur", "Action Echo", "Kinetic Trail")),
        VfxSeed("vfx_zbl", VfxCategory.ZOOM_BLUR, VisualEffectType.RADIAL_BLUR, LayerBlendMode.SCREEN,
            listOf("#00F0FF", "#8B5CF6", "#F43F5E"),
            listOf("Hyper Tunnel", "Center Punch Blur", "Warp Zoom", "Radial Spin", "Speed Focus", "Edge Stretch", "Vortex Zoom")),
        VfxSeed("vfx_dstn", VfxCategory.DISTORTION, VisualEffectType.WAVE_DISTORTION, LayerBlendMode.NORMAL,
            listOf("#06B6D4", "#A855F7", "#F59E0B"),
            listOf("Heat Ripple", "Liquid Wave", "Shock Ring", "Fisheye Curve", "Holo Warp", "Dream Pulse", "Glass Refract")),
        VfxSeed("vfx_prl", VfxCategory.PARALLAX, VisualEffectType.DROP_SHADOW_REFLECTION, LayerBlendMode.NORMAL,
            listOf("#38BDF8", "#6366F1", "#14B8A6"),
            listOf("2.5D Float", "Layered Depth", "Card Tilt Shadow", "Horizon Drift", "Perspective Shift", "Floating Plane", "Deep Parallax")),
        VfxSeed("vfx_vig", VfxCategory.VIGNETTE, VisualEffectType.VIGNETTE, LayerBlendMode.MULTIPLY,
            listOf("#020617", "#0F172A", "#1E1B4B"),
            listOf("Cinema Edge", "Dark Focus", "Spotlight Oval", "Anamorphic Matte", "Soft Corner", "Noir Shadow", "Stage Frame")),
        VfxSeed("vfx_grn", VfxCategory.FILM_GRAIN, VisualEffectType.FILM_GRAIN, LayerBlendMode.SOFT_OVERLAY,
            listOf("#94A3B8", "#64748B", "#CBD5E1"),
            listOf("35mm Kodak", "16mm Indie", "Monochrome Fine", "Analog Noise", "Cinema Crisp", "Vintage Grit", "Sensor Texture")),
        VfxSeed("vfx_msk", VfxCategory.MASK_EFFECTS, VisualEffectType.COLOR_GRADE, LayerBlendMode.NORMAL,
            listOf("#00F0FF", "#F59E0B", "#EC4899"),
            listOf("Circle Aperture", "Diagonal Split Mask", "Rounded Reveal", "Split Curtain", "Letterbox Bars", "Spotlight Iris", "Grid Slice")),
        VfxSeed("vfx_txt", VfxCategory.TEXT_EFFECTS, VisualEffectType.GLOW_NEON, LayerBlendMode.ADDITIVE_GLOW,
            listOf("#FFFFFF", "#00F0FF", "#FACC15"),
            listOf("Neon Outline", "3D Extrude Shadow", "Glitch Decode", "Liquid Shimmer", "Gradient Sweep", "Kinetic Punch", "Glassmorphism Plate")),
        VfxSeed("vfx_hud", VfxCategory.HUD_EFFECTS, VisualEffectType.SCANLINES, LayerBlendMode.ADDITIVE_GLOW,
            listOf("#00F0FF", "#10B981", "#38BDF8"),
            listOf("Targeting Reticle", "Blueprint Grid", "Telemetry Frame", "Radar Sweep", "Binary Border", "Diagnostic Corners", "Wave Equalizer")),
        VfxSeed("vfx_trn", VfxCategory.TRANSITIONS, VisualEffectType.LIGHT_LEAK, LayerBlendMode.SCREEN,
            listOf("#FF5E3A", "#00F0FF", "#A855F7"),
            listOf("Light Leak Burn", "Cross Zoom Flash", "Liquid Whip", "Prism Wipe", "Holo Glitch Cut", "Curtain Slide", "Morph Fade"))
    )

    val presets: List<VfxPreset> by lazy {
        seeds.flatMap { seed ->
            seed.names.mapIndexed { idx, name ->
                val intensity = (0.40f + (idx % 6) * 0.10f).coerceIn(0.30f, 0.95f)
                val dur = (900L + idx * 350L)
                VfxPreset(
                    id = "${seed.prefix}_${idx + 1}",
                    name = name,
                    category = seed.category,
                    baseEffect = seed.baseEffect,
                    defaultDurationMs = dur,
                    defaultIntensity = intensity,
                    accentColorHex = seed.colors[idx % seed.colors.size],
                    blendMode = seed.blendMode,
                    description = "${seed.category.displayName} preset (${(intensity * 100).toInt()}% intensity)",
                    performanceRequirement = if (seed.category in setOf(VfxCategory.DISTORTION, VfxCategory.ZOOM_BLUR)) "Medium (GPU Canvas)" else "Low (<1.5ms/frame)"
                )
            }
        }
    }

    fun getById(id: String?): VfxPreset? = id?.let { target -> presets.firstOrNull { it.id == target } }

    fun getByCategory(category: VfxCategory): List<VfxPreset> = presets.filter { it.category == category }

    fun search(query: String, category: VfxCategory? = null): List<VfxPreset> {
        val q = query.trim().lowercase(Locale.ROOT)
        return presets.filter { preset ->
            (category == null || preset.category == category) &&
                (q.isBlank() || preset.name.lowercase(Locale.ROOT).contains(q) ||
                    preset.category.displayName.lowercase(Locale.ROOT).contains(q) ||
                    preset.baseEffect.displayName.lowercase(Locale.ROOT).contains(q))
        }
    }

    fun selectPresetsForScene(
        scene: StoryboardScene,
        recentPresetIds: List<String> = emptyList(),
        maxCount: Int = 3
    ): List<VfxPreset> {
        val preferredCategories = when (scene.emotionalTone.lowercase(Locale.ROOT)) {
            "energetic", "dramatic" -> listOf(VfxCategory.GLOW, VfxCategory.RGB_SPLIT, VfxCategory.LENS_FLARE, VfxCategory.SPARKS)
            "sleek", "documentary" -> listOf(VfxCategory.LIGHT_SWEEP, VfxCategory.VIGNETTE, VfxCategory.PARALLAX, VfxCategory.FILM_GRAIN)
            "investigative" -> listOf(VfxCategory.HUD_EFFECTS, VfxCategory.GLITCH, VfxCategory.VIGNETTE, VfxCategory.MOTION_BLUR)
            else -> listOf(VfxCategory.BLOOM, VfxCategory.HUD_EFFECTS, VfxCategory.VIGNETTE, VfxCategory.DUST)
        }

        val chosen = mutableListOf<VfxPreset>()
        for (cat in preferredCategories) {
            if (chosen.size >= maxCount) break
            val pool = getByCategory(cat).filter { it.id !in recentPresetIds }.ifEmpty { getByCategory(cat) }
            val pick = pool[kotlin.math.abs((scene.sceneId + cat.name).hashCode()) % pool.size]
            chosen.add(pick)
        }
        return chosen
    }
}
