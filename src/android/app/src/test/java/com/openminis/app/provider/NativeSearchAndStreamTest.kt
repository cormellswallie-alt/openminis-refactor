package com.openminis.app.provider

import com.openminis.app.data.model.*
import com.openminis.app.provider.openai.OpenAIProvider
import com.openminis.app.provider.anthropic.AnthropicProvider
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.Dispatchers
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NativeSearchAndStreamTest {
    private val messages = listOf(LLMMessage(LLMMessage.Role.USER, "test"))
    private fun endpoint(type: ProviderType, url: String? = null) =
        ProviderInstance("id", "example", type, ProviderCredential.apiKey, customBaseURL = url)

    @Test fun searchRequiresSupportedEndpointAndModel() {
        assertNull(NativeWebSearch.resolve(endpoint(ProviderType.openAI), "gpt-5"))
        assertEquals(NativeWebSearch.RESPONSES, NativeWebSearch.resolve(endpoint(ProviderType.openAIResponses), "gpt-5"))
        assertNull(NativeWebSearch.resolve(endpoint(ProviderType.openAIResponses, "https://api.openai.com.other.example/v1"), "gpt-5"))
        assertNull(NativeWebSearch.resolve(endpoint(ProviderType.gemini), "gemini-2.5-flash"))
        assertEquals(NativeWebSearch.GEMINI, NativeWebSearch.resolve(endpoint(ProviderType.gemini), "gemini-3.1-pro-preview"))
        assertEquals(NativeWebSearch.QWEN, NativeWebSearch.resolve(endpoint(ProviderType.openAI,"https://dashscope.aliyuncs.com/compatible-mode/v1"),"qwen-plus"))
        assertEquals(NativeWebSearch.DEEPSEEK, NativeWebSearch.resolve(endpoint(ProviderType.openAI,"https://api.deepseek.com/v1"),"deepseek-flash"))
        assertNull(NativeWebSearch.resolve(endpoint(ProviderType.openAI,"https://api.deepseek.com/v1"),"deepseek-reasoner"))
    }

    @Test fun allToolFormatsMergeIdempotentlyWithoutDroppingLocalFunctions() {
        for (route in NativeWebSearch.entries) {
            val body = JSONObject("""{"tools":[{"type":"function","name":"read"}]}""")
            repeat(2) { route.applyTo(body) }
            val tools = body.getJSONArray("tools")
            assertEquals("read", tools.getJSONObject(0).getString("name"))
            if (route == NativeWebSearch.QWEN) {
                assertTrue(body.getBoolean("enable_search")); assertEquals(1, tools.length())
            } else assertEquals(2, tools.length())
            if (route == NativeWebSearch.GEMINI) assertTrue(body.getJSONObject("toolConfig").getBoolean("includeServerSideToolInvocations"))
        }
        assertTrue(Json.decodeFromString<ModelOverrides>("{}").isEmpty)
        val enabled = ModelOverrides(nativeWebSearch = true)
        assertFalse(enabled.isEmpty)
        assertEquals(enabled, Json.decodeFromString<ModelOverrides>(Json.encodeToString(enabled)))
    }

    @Test fun multilineSseBomNoBlankSeparatorAndUnicode() {
        val stream = StreamEvents(okio.Buffer().writeUtf8("\uFEFF:keepalive\r\nevent: piece\r\ndata: {\r\ndata: \"x\":\"中🌍\"}\r\n\r\ndata:{\"n\":1}\ndata: {\"n\":2}\ndata:[DONE]\n"))
        assertEquals("中🌍", JSONObject(stream.next()!!).getString("x")); assertEquals("piece", stream.event)
        assertEquals(1, JSONObject(stream.next()!!).getInt("n")); assertEquals(2, JSONObject(stream.next()!!).getInt("n"))
        assertEquals("[DONE]",stream.next()); assertNull(stream.next())
    }

    @Test fun responsesSearchOnlyRunsForChatAndPreservesTextAndCitations() = runBlocking {
        MockWebServer().use { server ->
            val provider = OpenAIProvider("test", model = LLMModel.gpt4oMini, basePath = server.url("/v1").toString().trimEnd('/'),useResponsesAPI=true)
            provider.nativeSearch = NativeWebSearch.RESPONSES
            repeat(2) { i ->
                server.enqueue(MockResponse().setBody("""data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"answer","annotations":[{"url":"https://example.org/"}]}]}]}}

"""))
                val stream = provider.streamMessage(messages,null,500)
                val chunks = (if (i==0) stream.flowOn(ChatSearchScope()) else stream).toList()
                val body = JSONObject(server.takeRequest().body.readUtf8())
                assertEquals(i==0,body.optJSONArray("tools")?.toString()?.contains("web_search") == true)
                val answer = chunks.filterIsInstance<LLMStreamChunk.Text>().joinToString("") { it.text }
                assertTrue(answer,answer.contains("answer")); assertEquals(i==0, answer.contains("example.org"))
                assertEquals(1, chunks.filterIsInstance<LLMStreamChunk.Finished>().size)
            }
        }
    }

    @Test fun claudeDeltaKeepsCacheAndInput() = runBlocking {
        MockWebServer().use { server ->
            val provider = AnthropicProvider(apiKey="test", basePath=server.url("/v1").toString().trimEnd('/'))
            server.enqueue(MockResponse().setBody("""event: message_start
data: {"message":{"usage":{"input_tokens":10,"cache_read_input_tokens":20,"cache_creation_input_tokens":2}}}

data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"ok"}}

data: {"type":"message_delta","usage":{"output_tokens":4},"delta":{"stop_reason":"end_turn"}}

data: {"type":"message_stop"}

"""))
            val usage = provider.streamMessage(messages,null,500).toList().filterIsInstance<LLMStreamChunk.Usage>().last().usage
            assertEquals(10, usage.inputTokens); assertEquals(4,usage.outputTokens)
            assertEquals(20,usage.cacheReadInputTokens); assertEquals(32,usage.latestContextTokens)
        }
    }

    @Test fun cancellationClosesBlockedResponseBeforeItsTimeout() = runBlocking {
        MockWebServer().use { server ->
            val provider = OpenAIProvider("test", model = LLMModel.gpt4oMini,
                basePath = server.url("/v1").toString().trimEnd('/'))
            server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE))
            val task = launch(Dispatchers.IO) { provider.streamMessage(messages, null, 200).toList() }
            assertNotNull(server.takeRequest(4, TimeUnit.SECONDS))
            withTimeout(3000) { task.cancelAndJoin() }
        }
    }

    @Test fun geminiAbruptEofIsNotSuccess() = runBlocking {
        MockWebServer().use { server ->
            val provider = com.openminis.app.provider.gemini.GeminiProvider("test", model = LLMModel.gemini25Flash,
                basePath = server.url("/").toString().trimEnd('/'))
            server.enqueue(MockResponse().setBody("""data: {"candidates":[{"content":{"parts":[{"text":"partial"}]}}]}

"""))
            val chunks = provider.streamMessage(messages, null, 200).toList()
            assertTrue(chunks.any { it is LLMStreamChunk.Text })
            assertFalse(chunks.any { it is LLMStreamChunk.Finished })
        }
    }
}
