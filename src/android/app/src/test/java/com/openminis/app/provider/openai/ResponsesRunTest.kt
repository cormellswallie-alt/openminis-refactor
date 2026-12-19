package com.openminis.app.provider.openai

import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.LLMStreamChunk
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ResponsesRunTest {
    private val provider = provider()
    private val run = ResponsesRun()
    private val start = listOf(user("task"))
    private val reply = LLMMessage(LLMMessage.Role.ASSISTANT, "answer")
    private val next = start + reply + user("correction")
    private val missing = JSONObject().put("code", "previous_response_not_found")

    private fun provider(url: String = "https://api.openai.com/v1") =
        OpenAIProvider(apiKey = "test", basePath = url, useResponsesAPI = true).apply { sessionId = "s" }
    private fun user(text: String) = LLMMessage(LLMMessage.Role.USER, text)
    private fun call(key: String, args: JSONObject = JSONObject()) =
        AgentContentPart.ToolUse("call_$key|fc_$key", "read", args)
    private fun result(key: String, value: String) = AgentContentPart.ToolResult("call_$key|fc_$key", "read", value)
    private fun body(messages: List<LLMMessage>, p: OpenAIProvider = provider) =
        p.buildResponsesAPIBody(messages, "rules", 512, stream = true)
    private fun prepare(messages: List<LLMMessage>, p: OpenAIProvider = provider) =
        run.prepare(p, body(messages, p).put("store", true), p.supportsStoredContinuation())

    private fun completed(output: JSONArray = JSONArray("""[{"type":"message","role":"assistant",
        "content":[{"type":"output_text","text":"answer"}]}]""")) = JSONObject()
        .put("type", "response.completed").put("response", JSONObject()
            .put("id", "resp_first").put("store", true).put("status", "completed").put("output", output))

    private fun seed(event: JSONObject = completed()) {
        val first = prepare(start)
        assertSame(first.full, first.wire)
        assertFalse(first.observe(event))
        first.commit()
    }

    @Test fun `store false relay sends identical input and skips re-escaping a large tool result`() {
        val relay = provider("https://relay.invalid/v1")
        val cache = ResponsesInputCache()
        val args = JSONObject().put("path", "old")
        val payload = "中\n\t\"\\</tag>".repeat(12000)
        val history = start + reply.copy(contentParts = listOf(call("a", args))) +
            user("").copy(contentParts = listOf(result("a", payload)))
        val first = body(history, relay)
        assertFalse(first.getBoolean("store"))
        assertEquals(first.toString(), cache.serialize(first))
        assertEquals(0, cache.reusedChars)
        args.put("path", "new")
        val second = body(history + user("change \"input\":[]"), relay)
        val expected = second.toString()
        assertEquals(expected, cache.serialize(second))
        assertEquals(expected, second.toString())
        assertTrue(cache.reusedChars >= payload.length)
        val items = second.getJSONArray("input")
        assertTrue(items.getJSONObject(1).getString("arguments").contains("new"))
        items.getJSONObject(2).put("output", "updated")
        assertEquals(second.toString(), cache.serialize(second))
        assertTrue(cache.reusedChars < payload.length)
        cache.clear()
        assertEquals(0, cache.reusedChars)
    }

    @Test fun `server confirmed parallel calls retain every result and correction in order`() {
        val output = JSONArray()
        for (key in listOf("a", "b")) output.put(JSONObject().put("type", "function_call")
            .put("call_id", "call_$key").put("id", "fc_$key").put("name", "read").put("arguments", "{ }"))
        seed(completed(output))
        val history = start + reply.copy(contentParts = listOf(call("a"), call("b"))) +
            user("").copy(contentParts = listOf(result("b", "B"), result("a", "A"))) + user("correct")
        val attempt = prepare(history)
        val delta = attempt.wire.getJSONArray("input")
        assertEquals(6, attempt.full.getJSONArray("input").length())
        assertEquals(3, delta.length())
        assertEquals("B", delta.getJSONObject(0).getString("output"))
        assertEquals("A", delta.getJSONObject(1).getString("output"))
        assertEquals("correct", delta.getJSONObject(2).getString("content"))
        assertEquals("rules", attempt.wire.getString("instructions"))
        assertEquals("resp_first", attempt.wire.getString("previous_response_id"))
        assertTrue(attempt.wire.toString().length < attempt.full.toString().length)
        assertTrue(attempt.reject(404, missing))
        assertFalse(attempt.reject(404, missing))
        assertFalse(attempt.full.has("previous_response_id"))
        assertEquals(attempt.full.toString(), attempt.serialize(attempt.full))
    }

    @Test fun `server id alone or store false on either side never enables continuation`() {
        for (field in listOf("store", "status", "id", "output")) {
            val event = completed()
            event.getJSONObject("response").remove(field)
            seed(event)
            assertFalse(prepare(next).wire.has("previous_response_id"))
        }
        val event = completed()
        event.getJSONObject("response").put("store", false)
        seed(event)
        assertFalse(prepare(next).wire.has("previous_response_id"))
        val first = run.prepare(provider, body(start), true)
        first.observe(completed())
        first.commit()
        assertFalse(prepare(next).wire.has("previous_response_id"))
        seed()
        val full = body(next)
        assertSame(full, run.prepare(provider, full, true).wire)
        assertFalse(full.getBoolean("store"))
    }

    @Test fun `edited prefix compaction rewritten assistant and changed instructions force replay`() {
        for (history in listOf(next.drop(1), listOf(user("changed")) + next.drop(1),
            start + reply.copy(content = "different") + user("continue"), start + reply)) {
            seed()
            val attempt = prepare(history)
            assertSame(attempt.full, attempt.wire)
        }
        seed()
        val full = body(next).put("store", true).put("instructions", "new instructions")
        assertSame(full, run.prepare(provider, full, true).wire)
    }

    @Test fun `late completion or switching provider model session prevents old checkpoint use`() {
        val older = prepare(start)
        prepare(start)
        older.observe(completed())
        older.commit()
        assertFalse(prepare(next).wire.has("previous_response_id"))
        seed()
        assertFalse(prepare(next, provider()).wire.has("previous_response_id"))
        seed()
        provider.sessionId = "another"
        assertFalse(prepare(next).wire.has("previous_response_id"))
        seed()
        provider.model = LLMModel(id = "other", displayName = "Other", provider = "test")
        assertFalse(prepare(next).wire.has("previous_response_id"))
        seed()
        run.clear()
        assertFalse(prepare(next).wire.has("previous_response_id"))
    }

    @Test fun `only previous response rejection before observable output may fall back once`() {
        val failed = JSONObject().put("type", "response.failed").put("response", JSONObject().put("error", missing))
        seed()
        val early = prepare(next)
        assertFalse(early.observe(JSONObject().put("type", "response.created")))
        assertTrue(early.observe(failed))
        assertFalse(early.observe(failed))
        for (type in listOf("response.output_item.added", "response.output_item.done", "response.output_text.delta",
            "response.function_call_arguments.delta", "response.reasoning_text.delta", "unknown")) {
            seed()
            val attempt = prepare(next)
            assertTrue(attempt.wire.has("previous_response_id"))
            assertFalse(attempt.observe(JSONObject().put("type", type)))
            assertFalse(attempt.observe(failed))
        }
        seed()
        val uncertain = prepare(next)
        assertFalse(uncertain.reject(500, missing))
        assertFalse(uncertain.reject(400, JSONObject().put("code", "context_length_exceeded")))
        uncertain.malformed()
        assertFalse(uncertain.reject(404, missing))
    }

    @Test fun `media external state and server tools bypass continuation without dropping input`() {
        for (key in listOf("previous_response_id", "conversation", "prompt", "truncation", "background")) {
            seed()
            val body = body(next).put("store", true).put(key, "explicit")
            assertSame(body, run.prepare(provider, body, true).wire)
            assertEquals("explicit", body.getString(key))
        }
        seed()
        val media = body(next).put("store", true)
        media.getJSONArray("input").getJSONObject(2).put("content", JSONArray().put(JSONObject().put("type", "input_image")))
        assertSame(media, run.prepare(provider, media, true).wire)
        assertEquals(media.toString(), ResponsesInputCache().serialize(media))
        seed()
        val search = body(next).put("store", true).put("tools", JSONArray().put(JSONObject().put("type", "web_search")))
        assertSame(search, run.prepare(provider, search, true).wire)
        assertFalse(provider("https://api.openai.com.example.invalid/v1").supportsStoredContinuation())
        provider.chatExtraBody = mapOf("input" to JSONArray())
        assertFalse(provider.supportsStoredContinuation())
    }

    @Test fun `closing the file session clears state even without uploads`() = runTest {
        val session = GptFileSession()
        val first = session.responses.prepare(provider, body(start).put("store", true), true)
        first.observe(completed())
        first.commit()
        session.close()
        val full = body(next).put("store", true)
        assertSame(full, session.responses.prepare(provider, full, true).wire)
    }

    @Test fun `stable tool schemas skip rebuilding and nested mutations or key order invalidate`() {
        val choices = mutableListOf("red", "green")
        val parameters = linkedMapOf(
            "first" to AgentToolParam("string", "one"),
            "second" to AgentToolParam("array", "two", items = AgentToolParam("string", "pick", enumValues = choices)),
        )
        val tools = List(32) { AgentToolDefinition("tool$it", "description", parameters) }
        val cache = ResponsesToolCache()
        var encodes = 0
        fun encode() = cache.build(tools) {
            encodes++
            OpenAIResponsesProtocol.toolJson(it)
        }
        val initial = encode()
        val baseline = provider.buildResponsesAPIBody(start, "rules", 512, true, tools = tools)
        assertEquals(baseline.getJSONArray("tools").toString(), initial.toString())
        assertSame(initial, encode())
        assertEquals(32, encodes)
        choices[0] = "blue"
        val updated = encode()
        assertTrue(updated.toString().contains("blue"))
        assertFalse(initial.toString().contains("blue"))
        parameters["first"] = checkNotNull(parameters.remove("first"))
        encode()
        assertEquals(96, encodes)
        cache.clear()
        encode()
        assertEquals(128, encodes)
    }

    @Test fun `successive increments use the latest stored id and retain complete replay history`() {
        provider.chatExtraBody = mapOf("store" to true)
        fun send(history: List<LLMMessage>) = run.prepare(provider, body(history), provider.supportsStoredContinuation())
        val first = send(start)
        first.observe(completed())
        first.commit()
        val second = send(next)
        assertEquals("resp_first", second.wire.getString("previous_response_id"))
        val event = completed()
        event.getJSONObject("response").put("id", "resp_second").put("previous_response_id", "resp_first")
        second.observe(event)
        second.commit()
        val third = send(next + reply + user("last"))
        assertEquals("resp_second", third.wire.getString("previous_response_id"))
        assertEquals(1, third.wire.getJSONArray("input").length())
        assertEquals(5, third.full.getJSONArray("input").length())
        assertEquals("last", third.wire.getJSONArray("input").getJSONObject(0).getString("content"))
    }

    @Test fun `malformed terminal state and stale parent cannot open a new chain`() {
        for (field in listOf("previous_response_id", "incomplete_details", "error")) {
            val event = completed()
            event.getJSONObject("response").put(field, "unexpected")
            seed(event)
            assertFalse(prepare(next).wire.has("previous_response_id"))
        }
        val partial = prepare(start)
        partial.observe(completed())
        partial.malformed()
        partial.commit()
        assertFalse(prepare(next).wire.has("previous_response_id"))
    }
    // Return synthetic frames directly from an application interceptor. No socket or DNS.
    private fun intercept(p: OpenAIProvider, respond: (Int) -> Pair<Int, String>): List<JSONObject> {
        val requests = mutableListOf<JSONObject>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val buffer = Buffer()
            checkNotNull(request.body).writeTo(buffer)
            requests.add(JSONObject(buffer.readUtf8()))
            val (status, data) = respond(requests.size)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status)
                .message("fixture").body(data.toResponseBody()).build()
        }.build()
        OpenAIProvider::class.java.getDeclaredField("client").apply { isAccessible = true }.set(p, client)
        return requests
    }

    @Test fun `real stream retries HTTP or SSE stale state with exact full body and one lifecycle`() = runBlocking {
        for (http in listOf(false, true)) {
            val p = provider().apply { chatExtraBody = mapOf("store" to true) }
            val session = GptFileSession()
            val requests = intercept(p) { index ->
                when (index) {
                    1, 3 -> 200 to "data: ${completed()}\n\n"
                    2 -> {
                        val rejection = JSONObject().put("type", "error").put("error", missing)
                        if (http) 400 to rejection.toString() else 200 to "data: $rejection\n\n"
                    }
                    else -> error("unexpected extra retry")
                }
            }
            try {
                p.streamMessage(start, "rules", 512).flowOn(session).toList()
                val chunks = p.streamMessage(next, "rules", 512).flowOn(session).toList()
                assertEquals(3, requests.size)
                assertEquals("resp_first", requests[1].getString("previous_response_id"))
                assertEquals(1, requests[1].getJSONArray("input").length())
                assertEquals(JSONObject(body(next, p).toString()).toString(), requests[2].toString())
                assertEquals(1, chunks.count { it is LLMStreamChunk.Started })
                assertEquals(1, chunks.count { it is LLMStreamChunk.Finished })
                assertEquals("answer", chunks.filterIsInstance<LLMStreamChunk.Text>().single().text)
            } finally { session.close() }
        }
    }

    @Test fun `unseparated output or malformed frame prevents stale continuation replay`() = runBlocking {
        for (frame in listOf("event: response.output_text.delta\r\ndata: {\r\ndata: \"delta\":\"中🌍\"}", "data: {bad}")) {
            val p = provider().apply { chatExtraBody = mapOf("store" to true) }
            val session = GptFileSession()
            val rejection = JSONObject().put("type", "error").put("error", missing)
            val requests = intercept(p) { index ->
                if (index == 1) 200 to "data: ${completed()}\n\n"
                else 200 to "$frame\r\ndata:$rejection\r\n"
            }
            try {
                p.streamMessage(start, "rules", 512).flowOn(session).toList()
                val result = runCatching { p.streamMessage(next, "rules", 512).flowOn(session).toList() }
                assertTrue(result.isFailure)
                assertEquals(2, requests.size)
                assertEquals("resp_first", requests[1].getString("previous_response_id"))
            } finally { session.close() }
        }
    }

    @Test fun `real stream cannot replay after early tool start`() = runBlocking {
        val p = provider().apply { chatExtraBody = mapOf("store" to true) }
        val session = GptFileSession()
        val started = JSONObject("""{"type":"response.output_item.added","item":{"type":"function_call",
            "id":"fc_x","call_id":"call_x","name":"read"}}""")
        val error = JSONObject().put("type", "error").put("error", missing)
        val requests = intercept(p) { index ->
            if (index == 1) 200 to "data: ${completed()}\n\n"
            else 200 to "data: $started\n\ndata: $error\n\n"
        }
        try {
            p.streamMessage(start, "rules", 512).flowOn(session).toList()
            val failure = runCatching { p.streamMessage(next, "rules", 512).flowOn(session).toList() }
            assertTrue(failure.isFailure)
            assertEquals(2, requests.size)
            assertTrue(requests[1].has("previous_response_id"))
        } finally { session.close() }
    }

    @Test fun `relay stream with store false ignores misleading stored completion and sends full context`() = runBlocking {
        val p = provider("https://relay.invalid/v1")
        val session = GptFileSession()
        val requests = intercept(p) { 200 to "data: ${completed()}\n\n" }
        try {
            p.streamMessage(start, "rules", 512).flowOn(session).toList()
            p.streamMessage(next, "rules", 512).flowOn(session).toList()
            assertEquals(2, requests.size)
            assertTrue(requests.all { !it.getBoolean("store") && !it.has("previous_response_id") })
            assertEquals(JSONObject(body(next, p).toString()).toString(), requests.last().toString())
        } finally { session.close() }
    }

    @Test fun `oversized items and ambiguous envelope markers bypass the row serializer`() {
        val cache = ResponsesInputCache()
        val big = body(listOf(user("x".repeat(512 * 1024 + 1))))
        repeat(2) { assertEquals(big.toString(), cache.serialize(big)) }
        assertEquals(0, cache.reusedChars)
        val nested = body(next).put("custom", JSONObject().put("input", JSONArray()))
        repeat(2) { assertEquals(nested.toString(), cache.serialize(nested)) }
        assertEquals(0, cache.reusedChars)
    }
}
