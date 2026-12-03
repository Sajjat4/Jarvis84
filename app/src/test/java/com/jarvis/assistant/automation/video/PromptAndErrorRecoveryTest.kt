package com.jarvis.assistant.automation.video

import com.jarvis.assistant.automation.video.motion.AssetCategory
import com.jarvis.assistant.automation.video.motion.AssetManifestItem
import com.jarvis.assistant.automation.video.motion.AssetStatus
import com.jarvis.assistant.automation.video.motion.CreativeDirection
import com.jarvis.assistant.automation.video.motion.MotionProjectBundle
import com.jarvis.assistant.automation.video.motion.MotionVisualTheme
import com.jarvis.assistant.automation.video.motion.PipelineStage
import com.jarvis.assistant.automation.video.motion.StoryboardScene
import com.jarvis.assistant.automation.video.motion.VideoAspectRatio
import com.jarvis.assistant.automation.video.motion.VideoProjectMetadata
import com.jarvis.assistant.automation.video.motion.VideoProjectStatus
import com.jarvis.assistant.automation.video.motion.ai.AiSceneArtworkGenerator
import com.jarvis.assistant.automation.video.motion.ai.DetectedVideoType
import com.jarvis.assistant.automation.video.motion.ai.ProductionValidator
import com.jarvis.assistant.automation.video.motion.ai.PromptBriefAnalyzer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptAndErrorRecoveryTest {

    @Test
    fun `analyzes long structured prompt and preserves video type, values, duration, and beats`() {
        val longPrompt = buildString {
            appendLine("Create a step-by-step comparison and statistics data report video for NovaCloud AI vs LegacyHost.")
            appendLine("1. Revenue jumped by 340% to $1.8M ARR within 90 days across 1200 enterprise teams.")
            appendLine("2. Compare 60 fps hardware rendering speed vs 14.5 seconds cold startup latency.")
            appendLine("3. Highlight Starter Plan at $19/mo, Pro Plan at $49/mo, and 99.99% uptime SLA.")
            appendLine("4. Deployment takes 3 steps via cloud.novadev.ai with 48% lower cost.")
            appendLine("5. Keep total pacing tight around 60 seconds in English.")
            append("Additional context: ".repeat(55))
            append("Final CTA: Upgrade before Friday for 25% bonus credits and 24/7 priority support!")
        }

        assertTrue(longPrompt.length > 1500)

        val brief = PromptBriefAnalyzer.analyze(
            topic = "NovaCloud AI Comparison Data Report",
            rawNotes = longPrompt,
            fallbackDurationSec = 90
        )

        assertTrue(
            "Expected COMPARISON or DATA_REPORT type, got ${brief.videoType}",
            brief.videoType == DetectedVideoType.COMPARISON || brief.videoType == DetectedVideoType.DATA_REPORT
        )
        assertEquals(60, brief.requestedDurationSec)
        assertTrue("Expected extracted values to contain 340%", brief.extractedValues.any { it.contains("340%") })
        assertTrue("Expected extracted values to contain $1.8M", brief.extractedValues.any { it.contains("1.8M") })
        assertTrue("Expected extracted values to contain 99.99%", brief.extractedValues.any { it.contains("99.99%") })
        assertTrue("Expected extracted values to contain 25%", brief.extractedValues.any { it.contains("25%") })
        assertTrue("Expected scene beats from long prompt", brief.sceneBeats.size >= 4)
        assertTrue(brief.structuredSummaryForAi.contains("CRITICAL VALUES"))
    }

    @Test
    fun `detects Bengali tutorial prompt accurately`() {
        val bnPrompt = "কিভাবে ঘরে বসে AI দিয়ে ৩ মিনিটের প্রফেশনাল টিউটোরিয়াল ভিডিও বানাবেন ধাপে ধাপে গাইড এবং ৯৫% সময় বাঁচান।"
        val brief = PromptBriefAnalyzer.analyze(topic = bnPrompt, fallbackDurationSec = 90)

        assertEquals(DetectedVideoType.TUTORIAL, brief.videoType)
        assertEquals(180, brief.requestedDurationSec)
        assertTrue(brief.extractedValues.any { it.contains("95") || it.contains("৯৫") })
    }

    @Test
    fun `ai artwork generator parses dynamic AI elements to SVG and fails cleanly on empty output`() {
        val aiResponse = """
            <think>Drafting bespoke NovaCloud ARR chart SVG spec...</think>
            ```json
            {
              "background": { "topHex": "#090D16", "bottomHex": "#142038", "accentGlowHex": "#22D3EE", "glowX": 0.7, "glowY": 0.3 },
              "elements": [
                { "type": "rect", "x": 0.12, "y": 0.16, "w": 0.76, "h": 0.68, "rx": 0.03, "fillHex": "#0F172A", "strokeHex": "#22D3EE", "strokeWidth": 3.0, "alpha": 0.9 },
                { "type": "bar", "x": 0.24, "y": 0.72, "w": 0.14, "h": 0.36, "fillHex": "#38BDF8", "valueLabel": "+340%", "label": "ARR" },
                { "type": "ring", "cx": 0.68, "cy": 0.48, "r": 0.14, "progress": 0.99, "fillHex": "#1E293B", "strokeHex": "#10B981", "label": "99.99%" }
              ]
            }
            ```
        """.trimIndent()

        val specRes = AiSceneArtworkGenerator.parseArtworkSpec(aiResponse, "deepseek/deepseek-chat")
        assertTrue(specRes.isSuccess)
        val spec = specRes.getOrThrow()
        assertEquals(3, spec.elements.size)

        val svg = AiSceneArtworkGenerator.buildSvgDocument(spec, 1280, 720)
        assertTrue(svg.contains("+340%"))
        assertTrue(svg.contains("99.99%"))
        assertTrue(svg.contains("<svg"))

        val emptyRes = AiSceneArtworkGenerator.parseArtworkSpec("""{"elements": []}""", "model")
        assertTrue("Empty AI artwork elements must fail cleanly without fallback templates", emptyRes.isFailure)
    }

    @Test
    fun `production validator blocks export when AI asset generation fails`() {
        val meta = VideoProjectMetadata(
            projectId = "proj_fail_gate",
            title = "Gate Test",
            topic = "Gate Test",
            createdAtMs = 1L,
            updatedAtMs = 1L,
            status = VideoProjectStatus.IN_PROGRESS,
            currentStage = PipelineStage.ASSET_COLLECT,
            progressPercent = 50,
            narrationStatusBn = "",
            aspectRatio = VideoAspectRatio.RATIO_16_9,
            targetDurationSec = 15,
            language = "en",
            visualTheme = MotionVisualTheme.MODERN_TECH
        )
        val bundle = MotionProjectBundle(
            metadata = meta,
            creativeDirection = CreativeDirection(openRouterModelUsed = "deepseek/deepseek-chat"),
            scenes = mutableListOf(
                StoryboardScene("s1", 0, "HOOK", "Hook", 0L, 5000L, 5000L, "Hello", "Hello", "Sub", "ROCKET")
            ),
            assetManifest = mutableListOf(
                AssetManifestItem(
                    assetId = "asset_s1",
                    sceneId = "s1",
                    title = "Hook visual",
                    category = AssetCategory.VECTOR_GRAPHIC,
                    prompt = "Custom chart",
                    targetResolution = "1280x720",
                    aspectRatio = "16:9",
                    requiresAlpha = false,
                    usageContext = "HOOK",
                    suggestedProvider = "OpenRouter AI Visual Engine",
                    status = AssetStatus.FAILED,
                    isRequired = true
                )
            )
        )

        val readiness = ProductionValidator.validateExportReadiness(bundle, availableStorageBytes = 500_000_000L)
        assertFalse(readiness.isReadyForFinalExport)
        assertEquals(1, readiness.missingRequiredAssets.size)
    }
}
