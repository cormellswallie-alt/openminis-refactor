package com.openminis.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelVendorAndFooterTest {

    @Test
    fun `resolveModelVendor prioritizes model family over OpenAI-compatible relay`() {
        assertEquals(
            ModelVendor.DEEPSEEK,
            resolveModelVendor("deepseek-chat", "DeepSeek V3", "openAI"),
        )
        assertEquals(
            ModelVendor.ANTHROPIC,
            resolveModelVendor("anthropic/claude-sonnet-4", "Claude Sonnet 4", "openRouter"),
        )
        assertEquals(
            ModelVendor.GEMINI,
            resolveModelVendor("gemini-2.5-pro", "Gemini 2.5 Pro", "openAI"),
        )
        assertEquals(
            ModelVendor.QWEN,
            resolveModelVendor("qwen3-235b", "Qwen 3", "openAI"),
        )
        assertEquals(
            ModelVendor.KIMI,
            resolveModelVendor("kimi-k2", "Kimi K2", "openAI"),
        )
        assertEquals(
            ModelVendor.ZHIPU,
            resolveModelVendor("glm-4.5", "GLM-4.5", "openAI"),
        )
        assertEquals(
            ModelVendor.XAI,
            resolveModelVendor("grok-3", "Grok 3", "xAI"),
        )
        assertEquals(
            ModelVendor.OPENAI,
            resolveModelVendor("gpt-4o", "GPT-4o", "openAI"),
        )
        assertEquals(
            ModelVendor.OPENAI,
            resolveModelVendor("o3-mini", "o3-mini", "openRouter"),
        )
        assertEquals(
            ModelVendor.META,
            resolveModelVendor("meta-llama/llama-3.3-70b", "Llama 3.3", "openRouter"),
        )
        assertEquals(
            ModelVendor.MISTRAL,
            resolveModelVendor("mistral-large", "Mistral Large", "openAI"),
        )
        assertEquals(
            ModelVendor.MINIMAX,
            resolveModelVendor("MiniMax-M1", "MiniMax M1", "openAI"),
        )
        assertEquals(
            ModelVendor.DOUBAO,
            resolveModelVendor("doubao-1.5-pro", "Doubao 1.5 Pro", "openAI"),
        )
    }

    @Test
    fun `resolveModelVendor falls back to providerType when custom model name is opaque`() {
        assertEquals(
            ModelVendor.ANTHROPIC,
            resolveModelVendor("custom-internal-v1", "My Custom Model", "anthropic"),
        )
        assertEquals(
            ModelVendor.OPENROUTER,
            resolveModelVendor("custom-internal-v1", "My Custom Model", "openRouter"),
        )
        assertEquals(
            ModelVendor.GENERIC,
            resolveModelVendor(null, null, null),
        )
    }

    @Test
    fun `ChatTokenUsage parses streamMs and computes tokensPerSecond`() {
        val parsed = ChatTokenUsage.parse(
            """{"inputTokens":120,"outputTokens":214,"cacheCreationTokens":0,"cacheReadTokens":0,"latestContextTokens":343,"streamMs":2000}""",
        )
        assertNotNull(parsed)
        assertEquals(343, parsed!!.latestContextTokens)
        assertEquals(2000L, parsed.streamMs)
        assertEquals(107.0, parsed.tokensPerSecond!!, 0.05)

        val noDuration = ChatTokenUsage.parse(
            """{"inputTokens":120,"outputTokens":214,"latestContextTokens":343}""",
        )
        assertNotNull(noDuration)
        assertNull(noDuration!!.tokensPerSecond)
    }

    @Test
    fun `buildFlatChatItems emits attributed AssistantHeader and AssistantFooter once turn ends`() {
        val u1 = ChatMessage(id = "u1", role = "user", content = "你好")
        val a1Streaming = ChatMessage(
            id = "a1",
            role = "assistant",
            content = "你好。",
            isStreaming = true,
            toolBlocks = listOf(AssistantBlock(id = "t1", kind = "text", content = "你好。")),
            modelId = "deepseek-chat",
            modelDisplayName = "DeepSeek V3",
            providerType = "openAI",
        )
        val streamingFlat = buildFlatChatItems(listOf(u1, a1Streaming))
        val header = streamingFlat.filterIsInstance<FlatChatItem.AssistantHeader>().single()
        assertEquals("DeepSeek V3", header.modelDisplayName)
        assertEquals("deepseek-chat", header.modelId)
        assertTrue(streamingFlat.filterIsInstance<FlatChatItem.AssistantFooter>().isEmpty())

        val usage = ChatTokenUsage(
            inputTokens = 100,
            outputTokens = 40,
            cacheCreationTokens = 0,
            cacheReadTokens = 0,
            latestContextTokens = 343,
            streamMs = 400L,
        )
        val a1Done = a1Streaming.copy(isStreaming = false, tokenUsage = usage, completedAt = 1_700_000_000_000L)
        val doneFlat = buildFlatChatItems(listOf(u1, a1Done))
        val footer = doneFlat.filterIsInstance<FlatChatItem.AssistantFooter>().single()
        assertEquals("a1", footer.messageId)
        assertEquals("你好。", footer.copyText)
        assertEquals(usage, footer.tokenUsage)
        assertTrue(footer.hasPrecedingUser)
    }
}
