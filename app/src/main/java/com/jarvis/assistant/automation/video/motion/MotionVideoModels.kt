package com.jarvis.assistant.automation.video.motion

import java.io.Serializable

/**
 * Comprehensive Data Models for JARVIS Autonomous AI Motion Graphics Production Engine.
 * Covers Creative Direction, Storyboards, Editable Timeline Layers, Keyframes, VFX,
 * 15 Transitions, 15 Asset Categories, 5-Track Sound Design, Pipeline Checkpoints, and Export Specs.
 */

enum class VideoPlatform(val displayName: String, val defaultRatio: VideoAspectRatio) {
    YOUTUBE_LONG("YouTube (16:9)", VideoAspectRatio.RATIO_16_9),
    YOUTUBE_SHORTS("YouTube Shorts (9:16)", VideoAspectRatio.RATIO_9_16),
    INSTAGRAM_REELS("Instagram Reels (9:16)", VideoAspectRatio.RATIO_9_16),
    FACEBOOK_VIDEO("Facebook Video (16:9)", VideoAspectRatio.RATIO_16_9),
    TIKTOK("TikTok (9:16)", VideoAspectRatio.RATIO_9_16),
    UNIVERSAL_SQUARE("Universal Feed (1:1)", VideoAspectRatio.RATIO_1_1)
}

enum class VideoAspectRatio(val ratioString: String, val width: Int, val height: Int) {
    RATIO_16_9("16:9", 1280, 720),
    RATIO_9_16("9:16", 720, 1280),
    RATIO_1_1("1:1", 720, 720);

    fun dimensionsFor(preset: ResolutionPreset): Pair<Int, Int> {
        val longEdge = preset.longEdgePx
        val shortEdge169 = (longEdge * 9) / 16
        return when (this) {
            RATIO_16_9 -> longEdge to shortEdge169
            RATIO_9_16 -> shortEdge169 to longEdge
            RATIO_1_1 -> preset.squarePx to preset.squarePx
        }
    }
}

enum class ResolutionPreset(val label: String, val longEdgePx: Int, val squarePx: Int, val bitrateBps: Int) {
    HD_720P("720p HD", 1280, 720, 4_000_000),
    FHD_1080P("1080p Full HD", 1920, 1080, 8_000_000),
    UHD_4K("4K Ultra HD", 3840, 2160, 20_000_000)
}

enum class FrameRateOption(val fps: Int, val label: String) {
    FPS_24(24, "24 FPS (Cinema)"),
    FPS_30(30, "30 FPS (Standard)"),
    FPS_60(60, "60 FPS (Smooth)")
}

enum class MotionVisualTheme(val displayName: String, val primaryColorHex: String, val secondaryColorHex: String, val bgHex: String) {
    MODERN_TECH("Modern Tech Cyan", "#00F0FF", "#7928CA", "#050B14"),
    CYBERPUNK_GLOW("Cyberpunk Neon", "#FF007F", "#00F0FF", "#0A0314"),
    AURORA_STORY("Aurora Emerald", "#00FFA3", "#00B8D4", "#03120E"),
    SUNSET_FIRE("Sunset Amber", "#FF5E3A", "#FF2A6D", "#140507"),
    MINIMAL_DARK("Midnight Minimal", "#60A5FA", "#38BDF8", "#030712")
}

enum class CameraMotionType {
    ZOOM_IN,
    ZOOM_OUT,
    PAN_LEFT,
    PAN_RIGHT,
    PARALLAX,
    PULSE,
    STATIC,
    TILT_2_5D_LEFT,
    TILT_2_5D_RIGHT,
    PUSH_IN_DRAMATIC,
    ORBIT_DRIFT
}

enum class SceneTransitionType {
    CROSSFADE,
    SLIDE_LEFT,
    SLIDE_UP,
    ZOOM_WIPE,
    DISSOLVE
}

/**
 * Full 15-Transition Production Catalog.
 */
enum class TransitionType15(val displayName: String) {
    FADE("Fade"),
    CROSS_DISSOLVE("Cross Dissolve"),
    ZOOM("Zoom"),
    WHIP_PAN("Whip Pan"),
    DIRECTIONAL_WIPE("Directional Wipe"),
    MASK_REVEAL("Mask Reveal"),
    GLITCH("Glitch"),
    LIGHT_SWEEP("Light Sweep"),
    FLASH("Flash"),
    MOTION_BLUR("Motion Blur"),
    MORPH("Morph"),
    SHAPE("Shape"),
    PARTICLE("Particle"),
    CINEMATIC_CAMERA("Cinematic Camera"),
    CUSTOM_KEYFRAME("Custom Keyframe");

    fun toLegacy(): SceneTransitionType = when (this) {
        FADE -> SceneTransitionType.CROSSFADE
        CROSS_DISSOLVE -> SceneTransitionType.DISSOLVE
        ZOOM -> SceneTransitionType.ZOOM_WIPE
        WHIP_PAN, DIRECTIONAL_WIPE -> SceneTransitionType.SLIDE_LEFT
        MASK_REVEAL -> SceneTransitionType.SLIDE_UP
        else -> SceneTransitionType.CROSSFADE
    }
}

enum class EasingType(val displayName: String) {
    LINEAR("Linear"),
    EASE_IN_OUT("Ease In/Out"),
    CUBIC_BEZIER("Cubic Bezier"),
    SPRING_OVERSHOOT("Spring Overshoot"),
    ANTICIPATION("Anticipation")
}

enum class TextAnimationStyle(val displayName: String) {
    KINETIC_POP("Kinetic Pop"),
    LETTER_BY_LETTER("Letter-by-Letter"),
    WORD_REVEAL("Word Reveal"),
    TYPEWRITER("Typewriter"),
    MASK_SLIDE("Mask Reveal Slide"),
    TRACKING_EXPAND("Tracking Expand"),
    EXTRUDED_3D("3D Depth Extruded"),
    GLITCH_DECODE("Glitch Decode")
}

enum class VisualEffectType(val displayName: String) {
    GLOW_NEON("Glow / Neon"),
    BLOOM("Bloom"),
    MOTION_BLUR("Motion Blur"),
    RADIAL_BLUR("Radial Blur"),
    GAUSSIAN_SOFT("Soft Diffusion"),
    LENS_FLARE("Lens Flare"),
    LIGHT_RAYS("Light Rays"),
    CHROMATIC_ABERRATION("Chromatic Aberration"),
    RGB_SPLIT("RGB Split"),
    SCANLINES("CRT Scanlines"),
    FILM_GRAIN("Film Grain"),
    VIGNETTE("Cinematic Vignette"),
    LIGHT_LEAK("Light Leak"),
    COLOR_GRADE("Color Grading"),
    WAVE_DISTORTION("Wave Distortion"),
    DROP_SHADOW_REFLECTION("Shadow & Reflection")
}

enum class ParticlePreset(val displayName: String) {
    NONE("None"),
    FLOATING_BOKEH("Floating Bokeh"),
    ENERGY_STREAMS("Energy Streams"),
    AMBIENT_DUST("Ambient Dust"),
    SPARK_SHOWER("Sparks"),
    NEURAL_NETWORK("Digital Network"),
    ORBIT_TRAILS("Motion Trails"),
    BURST_EXPLOSION("Particle Explosion")
}

enum class VectorOverlayType(val displayName: String) {
    NONE("None"),
    HUD_RETICLE("HUD Reticle"),
    AUDIO_WAVEFORM("Audio Waveform"),
    EQUALIZER_BARS("Equalizer Bars"),
    PROGRESS_RING("Progress Ring"),
    SCANNER_GRID("Scanner Grid"),
    DATA_CHART("Animated Chart"),
    LOGO_BADGE("Brand Logo Badge"),
    MORPHING_GEOMETRY("Morphing Shapes"),
    TIMELINE_AXIS("Timeline Indicator")
}

enum class LayerBlendMode {
    NORMAL,
    ADDITIVE_GLOW,
    SCREEN,
    MULTIPLY,
    SOFT_OVERLAY
}

enum class LayerType {
    BACKGROUND,
    MEDIA_ASSET,
    VECTOR_HUD,
    PARTICLES,
    TYPOGRAPHY,
    VFX_OVERLAY,
    CAPTIONS
}

enum class SoundEffectType {
    NONE,
    WHOOSH,
    TECH_CHIME,
    POP,
    SWEEP,
    BELL
}

enum class SfxKind(val displayName: String) {
    NONE("None"),
    UI_CLICK("UI Click"),
    DIGITAL_BEEP("Digital Beep"),
    NOTIFICATION_CHIME("Notification"),
    WHOOSH("Whoosh"),
    SWISH("Swish"),
    CINEMATIC_IMPACT("Cinematic Impact"),
    RISER_BUILD("Riser"),
    ELECTRONIC_PULSE("Electronic Pulse"),
    SCANNING_SWEEP("Scanning"),
    MECHANICAL_CLICK("Mechanical UI"),
    AMBIENT_HUM("Ambient Texture"),
    TRANSITION_SWELL("Transition Swell")
}

enum class MusicGenre(val displayName: String, val defaultBpm: Int) {
    CINEMATIC("Cinematic", 92),
    ELECTRONIC("Electronic", 122),
    FUTURISTIC("Futuristic Sci-Fi", 112),
    AMBIENT("Ambient Atmospheric", 76),
    TECH_CORPORATE("Tech Corporate", 116),
    DOCUMENTARY("Documentary Pulse", 96),
    MINIMALIST("Minimalist Pluck", 104),
    DRAMATIC("Dramatic Tension", 100),
    ENERGETIC("Energetic Promo", 128)
}

enum class AudioTrackRole(val displayName: String) {
    VOICEOVER("Voice-over"),
    MUSIC("Music"),
    SFX("Sound Effects"),
    AMBIENT("Ambient"),
    EXTRA("Extra")
}

enum class EqPreset(val displayName: String) {
    FLAT("Flat Neutral"),
    VOICE_CLARITY("Voice Clarity (+Mid/Air)"),
    WARM_BASS("Warm Cinematic"),
    CRISP_AIR("Crisp Electronic")
}

enum class AssetCategory(val displayName: String) {
    AI_GENERATED_IMAGE("AI Image"),
    REAL_PHOTO_SCREENSHOT("Real Photo / Screenshot"),
    APP_LOGO_BRANDING("App Logo / Branding"),
    ICON_SET("Icon"),
    VECTOR_GRAPHIC("Vector Graphic / SVG"),
    BACKGROUND_VIDEO("Background Video Loop"),
    STOCK_BROLL("Stock B-Roll"),
    PARTICLE_OVERLAY("Particle Overlay"),
    UI_MOCKUP_SCREEN("UI Mockup / Screen"),
    CHART_DATA_GRAPHIC("Chart / Data Graphic"),
    VOICEOVER_AUDIO("Voice-Over"),
    BACKGROUND_MUSIC("Background Music"),
    SOUND_EFFECT("Sound Effect"),
    FONT_ASSET("Typography Font"),
    LUT_COLOR_PROFILE("Color / LUT Preset")
}

enum class AssetStatus(val displayName: String) {
    PLANNED("Planned"),
    GENERATING("Generating"),
    NEEDS_USER_ACTION("Needs User Action"),
    READY("Ready"),
    FAILED("Failed"),
    SKIPPED_OPTIONAL("Skipped (Optional)")
}

enum class VideoProjectStatus {
    PENDING,
    IN_PROGRESS,
    PAUSED,
    NEEDS_ASSETS,
    COMPLETED,
    FAILED,
    RETRYING
}

enum class PipelineStage(val stageNumber: Int, val titleEn: String, val titleBn: String) {
    INIT(1, "Initialization", "প্রস্তুতি চলছে"),
    PLANNING(2, "Intent & Creative Direction", "প্রজেক্টের উদ্দেশ্য ও ক্রিয়েটিভ ডিরেকশন নির্ধারণ হচ্ছে"),
    SCRIPTING(3, "Dynamic Script Generation", "AI দ্বারা ইউনিক স্ক্রিপ্ট তৈরি হচ্ছে"),
    STORYBOARD(4, "Storyboard & Motion Design", "দৃশ্য অনুযায়ী মোশন স্টোরিবোর্ড তৈরি হচ্ছে"),
    TOOL_DISCOVERY(5, "Engine & Encoder Verification", "হার্ডওয়্যার ভিডিও ও অডিও এনকোডার যাচাই হচ্ছে"),
    AUDIO_GEN(6, "Voiceover, Music & SFX Design", "ভয়েসওভার, ব্যাকগ্রাউন্ড মিউজিক ও সাউন্ড এফেক্ট তৈরি হচ্ছে"),
    ASSET_COLLECT(7, "Parallel Asset Analysis & Import", "অ্যাসেট ম্যানিফেস্ট ও মিডিয়া ইন্টেগ্রেশন চলছে"),
    MOTION_GRAPHICS(8, "Motion Graphics & VFX Render", "মোশন গ্রাফিক্স, পার্টিকেল, VFX ও ট্রানজিশন রেন্ডার হচ্ছে"),
    AUDIO_VIDEO_SYNC(9, "Multi-Track Audio-Video Mux", "৫-ট্র্যাক অডিও ও ভিডিও AAC/H.264-এ মার্জ হচ্ছে"),
    QUALITY_ASSURANCE(10, "Quality Assurance", "ভিডিও, অডিও ট্র্যাক ও মেটাডেটা যাচাই হচ্ছে"),
    FINAL_EXPORT(11, "Final Verified MP4 Export", "চূড়ান্ত MP4 ভিডিও গ্যালারিতে এক্সপোর্ট হচ্ছে"),
    COMPLETED(12, "Completed", "ভিডিও সম্পূর্ণ প্রস্তুত")
}

data class TransitionSpec(
    val type: TransitionType15 = TransitionType15.CROSS_DISSOLVE,
    val durationMs: Long = 550L,
    val easing: EasingType = EasingType.EASE_IN_OUT,
    val directionDegrees: Float = 0f,
    val intensity: Float = 0.85f
) : Serializable

enum class StudioInputMode(val displayName: String) {
    TEXT_TO_VIDEO("Text-to-Video"),
    AUDIO_TO_VIDEO("Audio-to-Video"),
    VIDEO_TO_VIDEO("Video-to-Video")
}

enum class TimelineTrackType(val displayName: String, val defaultOrder: Int) {
    MAIN_VIDEO("Main Video", 0),
    SECONDARY_VIDEO("Secondary Video", 1),
    IMAGES("Images", 2),
    GRAPHICS("Graphics", 3),
    TEXT("Text", 4),
    VOICEOVER("Voice-Over", 5),
    BACKGROUND_MUSIC("Background Music", 6),
    SOUND_EFFECTS("Sound Effects", 7),
    TRANSITIONS("Transitions", 8),
    VISUAL_EFFECTS("Visual Effects", 9)
}

enum class MaskType(val displayName: String) {
    NONE("None"),
    CIRCLE_SPOTLIGHT("Circle Spotlight"),
    ROUNDED_FRAME("Rounded Frame"),
    WIPE_HORIZONTAL("Horizontal Wipe"),
    WIPE_VERTICAL("Vertical Wipe"),
    SPLIT_DIAGONAL("Diagonal Split")
}

enum class AnimationFamily(val displayName: String) {
    KINETIC_TYPOGRAPHY("Kinetic Typography"),
    MOTION_GRAPHICS_2D("2D Motion Graphics"),
    TRANSFORM_3D("3D Perspective"),
    MORPH("Morph Animation"),
    PARALLAX("Parallax Depth"),
    PARTICLE_SYSTEM("Particle System"),
    HOLOGRAPHIC_UI("Holographic UI"),
    CAMERA_MOVEMENT("Camera Movement"),
    OBJECT_REVEAL("Object Reveal"),
    PATH_ANIMATION("Motion Path"),
    SCALE_ROTATION("Scale & Rotation"),
    MASK_REVEAL("Mask Reveal"),
    LIGHT_SWEEP("Light Sweep"),
    GLITCH("Glitch"),
    LIQUID_TRANSITION("Liquid Transition"),
    SHAPE_TRANSFORM("Shape Transformation"),
    DATA_VISUALIZATION("Data Visualization"),
    AUDIO_REACTIVE("Audio-Reactive")
}

data class KeyframeSpec(
    val timeFraction: Float = 0f,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
    val scaleX: Float = 1f,
    val scaleY: Float = 1f,
    val rotationDeg: Float = 0f,
    val opacity: Float = 1f,
    val easing: EasingType = EasingType.EASE_IN_OUT
) : Serializable

data class MotionPathSpec(
    val enabled: Boolean = false,
    val controlX: Float = 0f,
    val controlY: Float = -0.15f,
    val endX: Float = 0f,
    val endY: Float = 0f,
    val curveType: String = "QUADRATIC"
) : Serializable

data class MaskSpec(
    val type: MaskType = MaskType.NONE,
    val feather: Float = 0.08f,
    val progress: Float = 1.0f,
    val inverted: Boolean = false
) : Serializable

data class ColorCorrectionSpec(
    val brightness: Float = 0f,
    val contrast: Float = 1f,
    val saturation: Float = 1f,
    val hueShiftDeg: Float = 0f,
    val blurRadius: Float = 0f,
    val glowIntensity: Float = 0.5f,
    val chromaKeyHex: String? = null,
    val chromaKeyTolerance: Float = 0.18f
) : Serializable

data class TimelineTrack(
    val trackId: String,
    val trackType: TimelineTrackType,
    var title: String = trackType.displayName,
    var locked: Boolean = false,
    var visible: Boolean = true,
    var muted: Boolean = false,
    var heightWeight: Float = 1f
) : Serializable

data class TimelineMarker(
    val markerId: String,
    val timeMs: Long,
    var label: String,
    val colorHex: String = "#38BDF8"
) : Serializable

data class AttributionRecord(
    val provider: String,
    val sourceUrl: String,
    val creatorName: String,
    val licenseName: String,
    val assetExternalId: String = "",
    val downloadedAtMs: Long = System.currentTimeMillis()
) : Serializable

data class SpeechTranscriptSegment(
    val segmentId: String,
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val keywords: List<String> = emptyList(),
    val intensity: Float = 0.6f,
    val isPauseAfter: Boolean = false,
    val emotionCue: String = "neutral"
) : Serializable

data class VideoSourceInfo(
    val sourcePath: String,
    val displayName: String,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val rotationDeg: Int = 0,
    val fpsEstimate: Float = 30f,
    val hasAudioTrack: Boolean = true,
    val sceneCutTimestampsMs: List<Long> = emptyList(),
    val dominantColorsHex: List<String> = emptyList(),
    val keyframeThumbnailPaths: List<String> = emptyList(),
    val detectedStyleLabel: String = "Live Action"
) : Serializable

data class TimelineLayer(
    val layerId: String,
    val name: String,
    val layerType: LayerType,
    var visible: Boolean = true,
    var locked: Boolean = false,
    var startOffsetMs: Long = 0L,
    var endOffsetMs: Long = 6000L,
    var opacity: Float = 1.0f,
    var blendMode: LayerBlendMode = LayerBlendMode.NORMAL,
    var scale: Float = 1.0f,
    var offsetX: Float = 0f,
    var offsetY: Float = 0f,
    var rotationDeg: Float = 0f,
    var parallaxDepth: Float = 0.5f,
    var assetId: String? = null,
    var textContent: String? = null,
    var textAnimation: TextAnimationStyle = TextAnimationStyle.KINETIC_POP,
    var easingType: EasingType = EasingType.CUBIC_BEZIER,
    var colorHex: String? = null,
    // Professional Non-Destructive Editor Controls
    var scaleX: Float = 1.0f,
    var scaleY: Float = 1.0f,
    var anchorX: Float = 0.5f,
    var anchorY: Float = 0.5f,
    var trimInMs: Long = 0L,
    var trimOutMs: Long = 0L,
    var cropLeft: Float = 0f,
    var cropTop: Float = 0f,
    var cropRight: Float = 1f,
    var cropBottom: Float = 1f,
    var animationSpeed: Float = 1.0f,
    var trackType: TimelineTrackType = when (layerType) {
        LayerType.BACKGROUND -> TimelineTrackType.MAIN_VIDEO
        LayerType.MEDIA_ASSET -> TimelineTrackType.IMAGES
        LayerType.VECTOR_HUD, LayerType.PARTICLES -> TimelineTrackType.GRAPHICS
        LayerType.TYPOGRAPHY, LayerType.CAPTIONS -> TimelineTrackType.TEXT
        LayerType.VFX_OVERLAY -> TimelineTrackType.VISUAL_EFFECTS
    },
    var zIndex: Int = layerType.ordinal,
    var keyframes: MutableList<KeyframeSpec> = mutableListOf(),
    var motionPath: MotionPathSpec? = null,
    var maskSpec: MaskSpec = MaskSpec(),
    var colorCorrection: ColorCorrectionSpec = ColorCorrectionSpec(),
    var vfxPresetIds: MutableList<String> = mutableListOf(),
    var mediaFilePath: String? = null,
    var animationFamily: AnimationFamily = AnimationFamily.MOTION_GRAPHICS_2D
) : Serializable

data class CreativeDirection(
    val conceptSummary: String = "",
    val visualIdentity: String = "",
    val tone: String = "Dynamic",
    val targetAudience: String = "General",
    val palettePrimaryHex: String = "#00F0FF",
    val paletteSecondaryHex: String = "#7928CA",
    val paletteAccentHex: String = "#F59E0B",
    val paletteBgHex: String = "#050B14",
    val typographyFontFamily: String = "sans-serif-medium",
    val pacingBpm: Int = 116,
    val musicGenre: MusicGenre = MusicGenre.ELECTRONIC,
    val isAppPromotionMode: Boolean = false,
    val allowMatchingIdentity: Boolean = false,
    val openRouterModelUsed: String = "",
    val fingerprintSignature: String = ""
) : Serializable

data class AssetManifestItem(
    val assetId: String,
    val sceneId: String,
    val title: String,
    val category: AssetCategory,
    val prompt: String,
    val targetResolution: String = "1280x720",
    val aspectRatio: String = "16:9",
    val requiresAlpha: Boolean = false,
    val usageContext: String = "Background",
    var suggestedProvider: String = "Internal / Photo Picker",
    var status: AssetStatus = AssetStatus.PLANNED,
    var isRequired: Boolean = false,
    var isApproved: Boolean = false,
    var localFilePath: String? = null,
    var fileHashSha256: String? = null,
    var errorReason: String? = null,
    var createdAtMs: Long = System.currentTimeMillis(),
    var attribution: AttributionRecord? = null,
    var resolutionStepUsed: String = ""
) : Serializable

data class AudioTrackClip(
    val clipId: String,
    val trackRole: AudioTrackRole,
    val sceneId: String? = null,
    var label: String,
    var filePath: String? = null,
    var startMs: Long = 0L,
    var durationMs: Long = 4000L,
    var trimStartMs: Long = 0L,
    var volume: Float = 1.0f,
    var fadeInMs: Long = 120L,
    var fadeOutMs: Long = 180L,
    var loop: Boolean = false,
    var duckUnderVoiceover: Boolean = false,
    var eqPreset: EqPreset = EqPreset.FLAT,
    var stereoPan: Float = 0f,
    var muted: Boolean = false,
    var solo: Boolean = false
) : Serializable

enum class VoiceEngineMode(val displayName: String) {
    SYSTEM_NEURAL_TTS("Neural Voice (Natural HD)"),
    OPENROUTER_AI_VOICE("OpenRouter AI Voice (Fallback HD TTS)"),
    SILENT_NO_VO("No Voiceover (Music & SFX Only)")
}

enum class VisualLayoutStyle(val displayName: String) {
    HERO_CALLOUT("Hero Callout Card"),
    SPLIT_COMPARISON("Split Insight Panel"),
    DATA_DASHBOARD("Data & Metrics Dashboard"),
    DEVICE_FRAME("Device Mockup Frame"),
    TIMELINE_NODES("Process & Node Graph"),
    CODE_TERMINAL("Tech & Code Terminal"),
    BLUEPRINT_SCHEMATIC("Geometric Blueprint"),
    QUOTE_SPOTLIGHT("Narrative Quote Spotlight")
}

data class PreUploadedAsset(
    val id: String,
    val uriString: String,
    val displayName: String,
    var label: String = "",
    var isSelected: Boolean = true,
    var localCachedPath: String? = null
) : Serializable

data class VideoGenerationRequest(
    val topic: String,
    val rawScriptOrNotes: String? = null,
    val targetDurationSeconds: Int = 90,
    val language: String = "bn",
    val visualTheme: MotionVisualTheme = MotionVisualTheme.MODERN_TECH,
    val targetPlatform: VideoPlatform = VideoPlatform.YOUTUBE_LONG,
    val aspectRatio: VideoAspectRatio = VideoAspectRatio.RATIO_16_9,
    val resolutionPreset: ResolutionPreset = ResolutionPreset.HD_720P,
    val frameRate: FrameRateOption = FrameRateOption.FPS_30,
    val enableSubtitles: Boolean = true,
    val includeMusic: Boolean = true,
    val isAppPromotionMode: Boolean = false,
    val allowMatchingSeriesStyle: Boolean = false,
    val preferredMusicGenre: MusicGenre? = null,
    val userUploadedAssets: List<PreUploadedAsset> = emptyList(),
    val voiceEngineMode: VoiceEngineMode = VoiceEngineMode.SYSTEM_NEURAL_TTS,
    val aiVoiceName: String = "nova",
    val sourceAudioUriString: String? = null,
    val sourceAudioDisplayName: String? = null,
    val precomputedSegmentDurationsMs: List<Long>? = null,
    val decodedSourceAudioPath: String? = null,
    val inputMode: StudioInputMode = StudioInputMode.TEXT_TO_VIDEO,
    val sourceVideoUriString: String? = null,
    val sourceVideoDisplayName: String? = null,
    val preserveOriginalAudio: Boolean = true,
    val preserveSourceAspectRatio: Boolean = true,
    val speechSegments: List<SpeechTranscriptSegment> = emptyList(),
    val videoSourceInfo: VideoSourceInfo? = null
) : Serializable

data class VideoScriptSection(
    val sectionNumber: Int,
    val sectionType: String,
    val title: String,
    val narrationText: String,
    val onScreenKeywords: List<String>,
    val visualActionDescription: String,
    val estimatedDurationSec: Int
) : Serializable

data class VideoScript(
    val topic: String,
    val language: String,
    val hook: VideoScriptSection,
    val intro: VideoScriptSection,
    val mainSections: List<VideoScriptSection>,
    val conclusion: VideoScriptSection,
    val callToAction: VideoScriptSection,
    val fullFormattedText: String
) : Serializable {
    fun getAllSections(): List<VideoScriptSection> {
        val list = mutableListOf<VideoScriptSection>()
        list.add(hook)
        list.add(intro)
        list.addAll(mainSections)
        list.add(conclusion)
        list.add(callToAction)
        return list
    }
}

data class StoryboardScene(
    val sceneId: String,
    val sceneIndex: Int,
    val sectionType: String,
    var title: String,
    var startMs: Long,
    var endMs: Long,
    var durationMs: Long,
    var voiceoverText: String,
    var onScreenHeadline: String,
    var onScreenSubtext: String,
    var iconCategory: String,
    var cameraMotion: CameraMotionType = CameraMotionType.ZOOM_IN,
    var transition: SceneTransitionType = SceneTransitionType.CROSSFADE,
    var soundEffect: SoundEffectType = SoundEffectType.TECH_CHIME,
    var audioFilePath: String? = null,
    var isRendered: Boolean = false,
    // Upgraded Motion Production Fields
    var visualPrompt: String = "",
    var transitionSpec: TransitionSpec = TransitionSpec(),
    var textAnimationStyle: TextAnimationStyle = TextAnimationStyle.KINETIC_POP,
    var vfxEffects: List<VisualEffectType> = listOf(VisualEffectType.GLOW_NEON, VisualEffectType.VIGNETTE),
    var particlePreset: ParticlePreset = ParticlePreset.NEURAL_NETWORK,
    var vectorOverlay: VectorOverlayType = VectorOverlayType.HUD_RETICLE,
    var sfxKind: SfxKind = SfxKind.WHOOSH,
    var palettePrimaryHex: String? = null,
    var paletteSecondaryHex: String? = null,
    var paletteAccentHex: String? = null,
    var paletteBgHex: String? = null,
    var mediaAssetPath: String? = null,
    var mediaAssetId: String? = null,
    var layers: MutableList<TimelineLayer> = mutableListOf(),
    var showCaptions: Boolean = true,
    var assignedPreUploadedId: String? = null,
    var visualLayoutStyle: VisualLayoutStyle = VisualLayoutStyle.HERO_CALLOUT,
    var secondaryMediaPaths: MutableList<String> = mutableListOf(),
    var shakeIntensity: Float = 0f,
    // Upgraded Motion Studio v0.33+ Fields
    var animationFamily: AnimationFamily = AnimationFamily.MOTION_GRAPHICS_2D,
    var animationReason: String = "Context-matched motion choreography",
    var sfxPresetId: String? = null,
    var vfxPresetIds: MutableList<String> = mutableListOf(),
    var sourceVideoStartMs: Long = 0L,
    var sourceVideoEndMs: Long = 0L,
    var useSourceVideoBackground: Boolean = false,
    var emotionalTone: String = "dynamic",
    var audioReactiveBoost: Float = 0.35f
) : Serializable

data class QualityAssuranceReport(
    val isPassed: Boolean,
    val fileExists: Boolean,
    val fileSizeFormatted: String,
    val durationMs: Long,
    val durationFormatted: String,
    val width: Int,
    val height: Int,
    val hasAudioTrack: Boolean,
    val checksPassed: List<String>,
    val warnings: List<String>,
    val measuredFps: Int = 30,
    val encodedFrameCount: Int = 0,
    val expectedFrameCount: Int = 0,
    val blackFramesDetected: Int = 0,
    val frozenFramesDetected: Int = 0,
    val timelineGapMs: Long = 0L,
    val audioPeakAmplitude: Float = 0f,
    val affectedSceneIds: List<String> = emptyList()
) : Serializable

data class VideoProjectMetadata(
    val projectId: String,
    val title: String,
    val topic: String,
    val createdAtMs: Long,
    var updatedAtMs: Long,
    var status: VideoProjectStatus,
    var currentStage: PipelineStage,
    var progressPercent: Int,
    var narrationStatusBn: String,
    var aspectRatio: VideoAspectRatio,
    var targetDurationSec: Int,
    var language: String,
    var visualTheme: MotionVisualTheme,
    var resolutionPreset: ResolutionPreset = ResolutionPreset.HD_720P,
    var frameRate: FrameRateOption = FrameRateOption.FPS_30,
    var scriptPath: String? = null,
    var storyboardPath: String? = null,
    var exportedVideoPath: String? = null,
    var exportedGalleryUri: String? = null,
    var masterAudioPath: String? = null,
    var durationFormatted: String? = null,
    var creativeDirection: CreativeDirection? = null,
    var qaReport: QualityAssuranceReport? = null,
    var lastError: String? = null,
    var voiceEngineMode: VoiceEngineMode = VoiceEngineMode.SYSTEM_NEURAL_TTS,
    var aiVoiceName: String = "nova",
    var sourceAudioPath: String? = null,
    var inputMode: StudioInputMode = StudioInputMode.TEXT_TO_VIDEO,
    var sourceVideoPath: String? = null,
    var manifestVersion: Int = 2
) : Serializable

data class MotionProjectBundle(
    val metadata: VideoProjectMetadata,
    var creativeDirection: CreativeDirection,
    var script: VideoScript? = null,
    var scenes: MutableList<StoryboardScene> = mutableListOf(),
    var assetManifest: MutableList<AssetManifestItem> = mutableListOf(),
    var audioTracks: MutableList<AudioTrackClip> = mutableListOf(),
    var isDraftReadyForPreview: Boolean = false,
    var preUploadedAssets: MutableList<PreUploadedAsset> = mutableListOf(),
    var tracks: MutableList<TimelineTrack> = TimelineTrackType.entries.map {
        TimelineTrack(trackId = "trk_${it.name.lowercase()}", trackType = it)
    }.toMutableList(),
    var markers: MutableList<TimelineMarker> = mutableListOf(),
    var videoSourceInfo: VideoSourceInfo? = null,
    var speechSegments: MutableList<SpeechTranscriptSegment> = mutableListOf(),
    var animationHistoryIds: MutableList<String> = mutableListOf(),
    var attributions: MutableList<AttributionRecord> = mutableListOf()
) : Serializable
