# Keep Gson model classes and generic TypeToken metadata for R8 full mode
-keepattributes Signature
-keepattributes *Annotation*
-keepattributes EnclosingMethod
-keepattributes InnerClasses

-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken
-keepclassmembers class * {
    @com.google.gson.annotations.SerializedName <fields>;
}

-keep class com.jarvis.assistant.data.model.** { *; }
-keep class com.jarvis.assistant.data.preferences.GeminiApiKeyEntry { *; }
-keep class com.jarvis.assistant.data.preferences.GeminiKeyStatus { *; }
-keep class com.jarvis.assistant.data.preferences.GeminiKeySwitchEvent { *; }
-keep class com.jarvis.assistant.data.social.** { *; }
-keep class com.jarvis.assistant.automation.state.EvidenceEntry { *; }
-keep class com.jarvis.assistant.automation.state.TaskExecutionState { *; }
-keep class com.jarvis.assistant.automation.video.motion.VideoErrorRecord { *; }
-keep class com.jarvis.assistant.automation.video.motion.SfxLibraryCatalog$** { *; }
-keep class com.jarvis.assistant.automation.video.motion.VfxLibraryCatalog$** { *; }
-keep class com.jarvis.assistant.automation.video.motion.ai.ProviderApiKeyEntry { *; }
-keep class com.jarvis.assistant.automation.video.motion.ai.OpenRouterModelInfo { *; }
-keep class com.jarvis.assistant.automation.video.motion.assets.CacheIndexEntry { *; }
-keep class com.jarvis.assistant.automation.video.motion.assets.AttributionRecord { *; }
-keep class com.jarvis.assistant.automation.video.motion.assets.AutonomousAssetToolRegistry$** { *; }
-keep class com.jarvis.assistant.diagnostics.LearnedPatternEntry { *; }
-keep class com.jarvis.assistant.diagnostics.DiagnosticsLearningDocument { *; }
-keep class com.jarvis.assistant.diagnostics.OptimizationHint { *; }
-keep class com.jarvis.assistant.wake.WakeCallCaptureRecord { *; }
-keep class com.jarvis.assistant.wake.WakeDiagnosticEntry { *; }
-keep class com.jarvis.assistant.automation.video.motion.VideoPlatform { *; }
-keep class com.jarvis.assistant.automation.video.motion.VideoAspectRatio { *; }
-keep class com.jarvis.assistant.automation.video.motion.ResolutionPreset { *; }
-keep class com.jarvis.assistant.automation.video.motion.FrameRateOption { *; }
-keep class com.jarvis.assistant.automation.video.motion.MotionVisualTheme { *; }
-keep class com.jarvis.assistant.automation.video.motion.CameraMotionType { *; }
-keep class com.jarvis.assistant.automation.video.motion.SceneTransitionType { *; }
-keep class com.jarvis.assistant.automation.video.motion.TransitionType15 { *; }
-keep class com.jarvis.assistant.automation.video.motion.EasingType { *; }
-keep class com.jarvis.assistant.automation.video.motion.TextAnimationStyle { *; }
-keep class com.jarvis.assistant.automation.video.motion.VisualEffectType { *; }
-keep class com.jarvis.assistant.automation.video.motion.ParticlePreset { *; }
-keep class com.jarvis.assistant.automation.video.motion.VectorOverlayType { *; }
-keep class com.jarvis.assistant.automation.video.motion.LayerBlendMode { *; }
-keep class com.jarvis.assistant.automation.video.motion.LayerType { *; }
-keep class com.jarvis.assistant.automation.video.motion.SoundEffectType { *; }
-keep class com.jarvis.assistant.automation.video.motion.SfxKind { *; }
-keep class com.jarvis.assistant.automation.video.motion.MusicGenre { *; }
-keep class com.jarvis.assistant.automation.video.motion.AudioTrackRole { *; }
-keep class com.jarvis.assistant.automation.video.motion.EqPreset { *; }
-keep class com.jarvis.assistant.automation.video.motion.AssetCategory { *; }
-keep class com.jarvis.assistant.automation.video.motion.AssetStatus { *; }
-keep class com.jarvis.assistant.automation.video.motion.VideoProjectStatus { *; }
-keep class com.jarvis.assistant.automation.video.motion.PipelineStage { *; }
-keep class com.jarvis.assistant.automation.video.motion.TransitionSpec { *; }
-keep class com.jarvis.assistant.automation.video.motion.StudioInputMode { *; }
-keep class com.jarvis.assistant.automation.video.motion.TimelineTrackType { *; }
-keep class com.jarvis.assistant.automation.video.motion.MaskType { *; }
-keep class com.jarvis.assistant.automation.video.motion.AnimationFamily { *; }
-keep class com.jarvis.assistant.automation.video.motion.KeyframeSpec { *; }
-keep class com.jarvis.assistant.automation.video.motion.MotionPathSpec { *; }
-keep class com.jarvis.assistant.automation.video.motion.MaskSpec { *; }
-keep class com.jarvis.assistant.automation.video.motion.ColorCorrectionSpec { *; }
-keep class com.jarvis.assistant.automation.video.motion.TimelineTrack { *; }
-keep class com.jarvis.assistant.automation.video.motion.TimelineMarker { *; }
-keep class com.jarvis.assistant.automation.video.motion.AttributionRecord { *; }
-keep class com.jarvis.assistant.automation.video.motion.SpeechTranscriptSegment { *; }
-keep class com.jarvis.assistant.automation.video.motion.VideoSourceInfo { *; }
-keep class com.jarvis.assistant.automation.video.motion.TimelineLayer { *; }
-keep class com.jarvis.assistant.automation.video.motion.CreativeDirection { *; }
-keep class com.jarvis.assistant.automation.video.motion.AssetManifestItem { *; }
-keep class com.jarvis.assistant.automation.video.motion.AudioTrackClip { *; }
-keep class com.jarvis.assistant.automation.video.motion.VoiceEngineMode { *; }
-keep class com.jarvis.assistant.automation.video.motion.VisualLayoutStyle { *; }
-keep class com.jarvis.assistant.automation.video.motion.PreUploadedAsset { *; }
-keep class com.jarvis.assistant.automation.video.motion.VideoGenerationRequest { *; }
-keep class com.jarvis.assistant.automation.video.motion.VideoScriptSection { *; }
-keep class com.jarvis.assistant.automation.video.motion.VideoScript { *; }
-keep class com.jarvis.assistant.automation.video.motion.StoryboardScene { *; }
-keep class com.jarvis.assistant.automation.video.motion.QualityAssuranceReport { *; }
-keep class com.jarvis.assistant.automation.video.motion.VideoProjectMetadata { *; }
-keep class com.jarvis.assistant.automation.video.motion.MotionProjectBundle { *; }
-keep class com.jarvis.assistant.offline.AiRoutingMode { *; }
-keep class com.jarvis.assistant.offline.OfflineAssetCategory { *; }
-keep class com.jarvis.assistant.offline.OfflineBackendType { *; }
-keep class com.jarvis.assistant.offline.DeviceRamTier { *; }
-keep class com.jarvis.assistant.offline.DeviceHardwareProfile { *; }
-keep class com.jarvis.assistant.offline.OfflineModelSpec { *; }
-keep class com.jarvis.assistant.offline.InstalledOfflineAsset { *; }
-keep class com.jarvis.assistant.offline.OfflineAssetDownloadState { *; }
-keep class com.jarvis.assistant.offline.ActiveBrainStatus { *; }
-keep class com.jarvis.assistant.orb.OrbCategory { *; }
-keep class com.jarvis.assistant.orb.OrbFilterTab { *; }
-keep class com.jarvis.assistant.orb.OrbBehaviorRole { *; }
-keep class com.jarvis.assistant.orb.OrbQualityLevel { *; }
-keep class com.jarvis.assistant.orb.OrbVisualMode { *; }
-keep class com.jarvis.assistant.orb.OrbVisualSpec { *; }
-keep class com.jarvis.assistant.orb.OrbPreset { *; }
-keep class com.jarvis.assistant.orb.OrbCombinationPreset { *; }
-keep class com.jarvis.assistant.orb.OrbCustomization { *; }
-keep class com.jarvis.assistant.orb.ConnectionType { *; }
-keep class com.jarvis.assistant.orb.SourceType { *; }
-keep class com.jarvis.assistant.orb.SourceStatus { *; }
-keep class com.jarvis.assistant.orb.KnowledgeSourceNode { *; }
-keep class com.jarvis.assistant.orb.ActiveSatelliteOrb { *; }
-keep class com.jarvis.assistant.orb.LivingOrbVoiceState { *; }
-keep class com.jarvis.assistant.orb.OrbSettingsSnapshot { *; }
-keep class com.jarvis.assistant.orb.LivingOrbRenderState { *; }
-keep class com.jarvis.assistant.diagnostics.DiagnosticCategory { *; }
-keep class com.jarvis.assistant.diagnostics.DiagnosticSummary { *; }
-keep class com.jarvis.assistant.diagnostics.JarvisDiagnosticEntry { *; }
-keep class com.jarvis.assistant.diagnostics.ExportedReportResult { *; }

# Keep JavascriptInterfaces for WebViews (Cyberpunk Orb & Settings Activity)
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Keep Vosk and JNA native libraries & models
-keep class org.vosk.** { *; }
-keep class com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.** { *; }
-keep class net.java.dev.jna.** { *; }
# JNA ships optional desktop AWT bridges that are not present on Android; app code does not use them.
-dontwarn java.awt.**

# Keep Room database models
-keep class androidx.room.** { *; }
-keep class * extends androidx.room.RoomDatabase


# ── Tech GPTx Security Module — keep rules ───────────────────────────────────
-keep class com.jarvis.assistant.security.SecurityManager { *; }
-keep class com.jarvis.assistant.security.DeveloperInfo { *; }
-keep class com.jarvis.assistant.security.AppIdentityVerifier { *; }

# Obfuscate everything else aggressively
-optimizationpasses 5
-allowaccessmodification
-repackageclasses 'tgptx'

# Remove Log calls in release builds (security: don't leak internals)
-assumenosideeffects class android.util.Log {
    public static int d(...);
    public static int v(...);
    public static int i(...);
}
