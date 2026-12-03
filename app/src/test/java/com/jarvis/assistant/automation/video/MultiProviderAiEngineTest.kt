package com.jarvis.assistant.automation.video

import com.jarvis.assistant.automation.video.motion.ai.MotionAiProvider
import com.jarvis.assistant.automation.video.motion.ai.OpenRouterClient
import com.jarvis.assistant.automation.video.motion.ai.OpenRouterConfig
import com.jarvis.assistant.automation.video.motion.ai.OpenRouterModelInfo
import com.jarvis.assistant.automation.video.motion.ai.OpenRouterModelRepository
import com.jarvis.assistant.automation.video.motion.ai.OpenRouterStageRole
import com.jarvis.assistant.automation.video.motion.ai.ProviderApiKeyEntry
import com.jarvis.assistant.automation.video.motion.ai.ProviderKeyStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiProviderAiEngineTest {

    @Test
    fun `provider enum exposes exact requested base URLs and defaults`() {
        assertEquals("https://api.apiqik.com/v1", MotionAiProvider.APIQIK.defaultBaseUrl)
        assertEquals("https://tokenharbor.ai/v1", MotionAiProvider.TOKENHARBOR.defaultBaseUrl)
        assertEquals("https://openrouter.ai/api/v1", MotionAiProvider.OPENROUTER.defaultBaseUrl)
        assertEquals("https://generativelanguage.googleapis.com/v1beta", MotionAiProvider.GEMINI.defaultBaseUrl)
        assertEquals("https://api.groq.com/openai/v1", MotionAiProvider.GROQ.defaultBaseUrl)

        assertEquals(MotionAiProvider.APIQIK, MotionAiProvider.fromId("apiqik"))
        assertEquals(MotionAiProvider.TOKENHARBOR, MotionAiProvider.fromId("TOKENHARBOR"))
        assertEquals(MotionAiProvider.GEMINI, MotionAiProvider.fromId("gemini"))
        assertEquals(MotionAiProvider.GROQ, MotionAiProvider.fromId("groq"))
        assertEquals(MotionAiProvider.OPENROUTER, MotionAiProvider.fromId("unknown"))

        assertEquals("deepseek-v4.1-plus", OpenRouterConfig.defaultRecommendedModelFor(MotionAiProvider.APIQIK))
        assertEquals("deepseek-v4.1-plus", OpenRouterConfig.defaultRecommendedModelFor(MotionAiProvider.TOKENHARBOR))
    }

    @Test
    fun `extractApiKeys splits multi-line comma and space separated keys without duplicates`() {
        val raw = """
            sk-apiqik-key-11111111, sk-apiqik-key-22222222
            sk-apiqik-key-11111111;
            sk-apiqik-key-33333333
            short
        """.trimIndent()
        val parsed = OpenRouterConfig.extractApiKeys(raw)
        assertEquals(
            listOf("sk-apiqik-key-11111111", "sk-apiqik-key-22222222", "sk-apiqik-key-33333333"),
            parsed
        )
    }

    @Test
    fun `provider key entry availability respects cooldown expiry and invalid status`() {
        val now = 1_000_000L
        val healthy = ProviderApiKeyEntry("1", "K1", "sk-1234567890abcd", status = ProviderKeyStatus.HEALTHY)
        assertTrue(healthy.isAvailableNow(now))
        assertTrue(healthy.maskedKey().contains("••••••"))

        val activeCooldown = ProviderApiKeyEntry(
            "2", "K2", "sk-1234567890abcd",
            status = ProviderKeyStatus.COOLDOWN,
            cooldownUntilMs = now + 60_000L
        )
        assertFalse(activeCooldown.isAvailableNow(now))
        assertTrue(activeCooldown.isAvailableNow(now + 65_000L))

        val invalid = ProviderApiKeyEntry("3", "K3", "sk-1234567890abcd", status = ProviderKeyStatus.INVALID)
        assertFalse(invalid.isAvailableNow(now + 10_000_000L))
    }

    @Test
    fun `classifyHttpFailure detects auth quota and model errors accurately`() {
        assertEquals(OpenRouterClient.ErrorKind.AUTH_INVALID, OpenRouterClient.classifyHttpFailure(401, "Unauthorized"))
        assertEquals(OpenRouterClient.ErrorKind.AUTH_INVALID, OpenRouterClient.classifyHttpFailure(403, "Forbidden"))
        assertEquals(OpenRouterClient.ErrorKind.QUOTA_OR_RATE_LIMIT, OpenRouterClient.classifyHttpFailure(402, "Insufficient credits"))
        assertEquals(OpenRouterClient.ErrorKind.QUOTA_OR_RATE_LIMIT, OpenRouterClient.classifyHttpFailure(429, "Rate limit exceeded"))
        assertEquals(OpenRouterClient.ErrorKind.QUOTA_OR_RATE_LIMIT, OpenRouterClient.classifyHttpFailure(500, "{\"error\":{\"message\":\"Monthly quota exceeded\"}}"))
        assertEquals(OpenRouterClient.ErrorKind.MODEL_UNAVAILABLE, OpenRouterClient.classifyHttpFailure(404, "model_not_found"))
    }

    @Test
    fun `extractJsonBlock strips think reasoning tags and markdown code fences`() {
        val raw = """
            <think>
            Let me design the storyboard JSON carefully.
            {"ignored": true}
            </think>
            ```json
            {"conceptSummary": "Neon Circuit", "sceneCount": 5}
            ```
        """.trimIndent()
        assertEquals("{\"conceptSummary\": \"Neon Circuit\", \"sceneCount\": 5}", OpenRouterClient.extractJsonBlock(raw))
    }

    @Test
    fun `failover and model selection remain strictly isolated to primary operator and prioritize deepseek v4_1 plus and fable 5`() {
        val mixedCatalog = listOf(
            OpenRouterModelInfo(
                id = "gpt-4o-mini",
                name = "GPT-4o Mini",
                provider = "openai",
                contextLength = 128_000,
                supportsJsonOutput = true,
                aiProviderId = MotionAiProvider.APIQIK.id
            ),
            OpenRouterModelInfo(
                id = "gemini-4-argon",
                name = "Gemini 4 Argon",
                provider = "google",
                contextLength = 256_000,
                supportsJsonOutput = true,
                aiProviderId = MotionAiProvider.APIQIK.id
            ),
            OpenRouterModelInfo(
                id = "fable-5",
                name = "Fable 5",
                provider = "fable",
                contextLength = 128_000,
                supportsJsonOutput = true,
                isFree = true,
                aiProviderId = MotionAiProvider.APIQIK.id
            ),
            OpenRouterModelInfo(
                id = "deepseek-v4.1-plus",
                name = "DeepSeek V4.1 Plus",
                provider = "deepseek",
                contextLength = 131_072,
                supportsJsonOutput = true,
                aiProviderId = MotionAiProvider.APIQIK.id
            ),
            // Foreign operator model must NEVER be chosen when APIQIK is active!
            OpenRouterModelInfo(
                id = "groq/llama-foreign",
                name = "Foreign Groq Model",
                provider = "groq",
                contextLength = 131_072,
                supportsJsonOutput = true,
                aiProviderId = MotionAiProvider.GROQ.id
            )
        )

        val picked = OpenRouterModelRepository.pickBestModelFromCatalog(
            provider = MotionAiProvider.APIQIK,
            manualSelectedId = "fable-5",
            catalogue = mixedCatalog,
            role = OpenRouterStageRole.CREATIVE_DIRECTOR
        )
        assertEquals("deepseek-v4.1-plus", picked)

        val candidates = OpenRouterModelRepository.selectFailoverCandidatesForCatalog(
            provider = MotionAiProvider.APIQIK,
            manualSelectedId = "deepseek-v4.1-plus",
            autoSelect = true,
            catalogue = mixedCatalog,
            role = OpenRouterStageRole.STORYBOARD_DIRECTOR,
            maxAttempts = 4
        )
        assertTrue(candidates.contains("deepseek-v4.1-plus"))
        assertTrue(candidates.contains("fable-5"))
        assertTrue(candidates.contains("gemini-4-argon"))
        assertFalse(candidates.contains("groq/llama-foreign"))

        // Manual lock allows custom models without '/' (e.g. fable-5) directly
        val lockedCandidates = OpenRouterModelRepository.selectFailoverCandidatesForCatalog(
            provider = MotionAiProvider.TOKENHARBOR,
            manualSelectedId = "fable-5",
            autoSelect = false,
            catalogue = mixedCatalog,
            role = OpenRouterStageRole.SCRIPTWRITER
        )
        assertEquals(listOf("fable-5"), lockedCandidates)
    }
}
