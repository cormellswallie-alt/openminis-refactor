package com.openminis.app.provider

import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.network.NetworkMonitor
import com.openminis.app.provider.anthropic.AnthropicProvider
import com.openminis.app.provider.gemini.GeminiProvider
import com.openminis.app.provider.openai.OpenAIProvider
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class ProviderStreamingTransportTest {
    private val messages = listOf(LLMMessage(LLMMessage.Role.USER, "test"))
    private fun delta(value: String) = """data: {"choices":[{"delta":{"content":"$value"}}]}""" + "\n"

    @Test fun transportSharesTlsAndPoolButListenersArePerCall() {
        val client = OpenAIProvider("first").client
        assertSame(client, OpenAIProvider("second").client)
        assertSame(ProviderHttp.client.dispatcher, client.dispatcher)
        assertSame(ProviderHttp.client.sslSocketFactory, client.sslSocketFactory)
        assertSame(NetworkMonitor.sharedLLMConnectionPool, client.connectionPool)
        assertEquals(30000, client.connectTimeoutMillis)
        assertEquals(30000, client.writeTimeoutMillis)
        assertEquals(600000, client.readTimeoutMillis)
        val request = Request.Builder().url("https://example.invalid/").build()
        val factory = client.eventListenerFactory
        assertNotSame(factory.create(client.newCall(request)), factory.create(client.newCall(request)))
    }

    @Test fun successiveProvidersReuseHttpConnectionAndKeepHeadersLocal() = runBlocking {
        MockWebServer().use { server ->
            val url = server.url("/v1").toString().trimEnd('/')
            val providers = listOf(OpenAIProvider("one", basePath = url), AnthropicProvider("two", basePath = url),
                GeminiProvider("three", basePath = url))
            val frames = listOf(delta("a") + "data:[DONE]\n",
                "event:content_block_delta\r\ndata:{\"delta\":{\"type\":\"text_delta\",\"text\":\"b\"}}\r\n" +
                    "event:message_delta\r\ndata:{\"delta\":{\"stop_reason\":\"end_turn\"}}\r\n\r\n",
                "data:{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"c\"}]},\"finishReason\":\"STOP\"}]}\n\n")
            providers.forEachIndexed { i, provider ->
                server.enqueue(MockResponse().setBody(frames[i]))
                val chunks = provider.streamMessage(messages, null, 128).toList()
                assertEquals(('a' + i).toString(), chunks.filterIsInstance<LLMStreamChunk.Text>().single().text)
                assertEquals(1, chunks.filterIsInstance<LLMStreamChunk.Finished>().size)
                val request = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                assertEquals(i, request.sequenceNumber)
                assertEquals(request.body.size, request.getHeader("Content-Length")!!.toLong())
                assertEquals(listOf("Bearer one", "Bearer two", "Bearer three")[i], request.getHeader("Authorization"))
            }
        }
    }

    @Test fun boundedFlowDeliversEveryDeltaInOrderToSuspendingConsumer() = runBlocking {
        MockWebServer().use { server ->
            val url = server.url("/v1").toString().trimEnd('/')
            val expected = (0..512).map { "中🌍$it" }
            server.enqueue(MockResponse().setChunkedBody(expected.joinToString("") { delta(it) } + "data: [DONE]\n", 31))
            val received = mutableListOf<String>()
            var finished = 0
            OpenAIProvider("test", basePath = url).streamMessage(messages, null, 1024).collect {
                yield()
                if (it is LLMStreamChunk.Text) received.add(it.text)
                if (it is LLMStreamChunk.Finished) finished++
            }
            assertEquals(expected, received)
            assertEquals(1, finished)
        }
    }

    @Test fun firstJsonArrivesBeforeNextLineAndCancellationUnblocksRead() = runBlocking {
        MockWebServer().use { server ->
            val url = server.url("/v1").toString().trimEnd('/')
            // Keep the socket open with an outstanding body. No timer supplies the next frame.
            val first = delta("首🌍")
            server.enqueue(MockResponse().setBody(first).setHeader("Content-Length", first.toByteArray().size + 100))
            val arrived = CompletableDeferred<String>()
            val task = launch {
                OpenAIProvider("test", basePath = url).streamMessage(messages, null, 128).collect {
                    if (it is LLMStreamChunk.Text) arrived.complete(it.text)
                }
            }
            try {
                assertEquals("首🌍", withTimeout(10000) { arrived.await() })
            } finally {
                withTimeout(10000) { task.cancelAndJoin() }
            }
        }
    }
}
