package com.openminis.app.provider.openai

import com.openminis.app.data.db.MessageEntity
import com.openminis.app.data.model.*
import com.openminis.app.provider.ChatSearchScope
import com.openminis.app.provider.NativeWebSearch
import com.openminis.app.provider.ProviderFactory
import com.openminis.app.ui.chat.ChatMessageMapper
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.toList
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.util.Base64
import java.util.concurrent.TimeUnit

class GptInputsTest {
    @get:Rule val folder = TemporaryFolder()
    private val astra = LLMModel.gpt63Astra
    private val audio = LLMModel.gptAudio15
    private val api = ProviderInstance("open", "OpenAI", ProviderType.openAI, ProviderCredential.apiKey, useResponsesAPI = true)
    private val chat = api.copy(useResponsesAPI = false)
    private val inputs = GptInputs.resolve(api, astra)!!
    private fun file(ext: String, mime: String, owner: String = api.id): LLMMessage.InputFile {
        val source = File(System.getenv("MINIS_MEDIA_FIXTURES") ?: folder.root.path, "clip.$ext")
        val f = folder.newFile("test-${System.nanoTime()}.$ext")
        f.writeBytes(if (source.isFile) source.readBytes() else ByteArray(197_105) { (it * 19).toByte() })
        return LLMMessage.InputFile(f, f.name, mime, owner)
    }
    private fun message(vararg files: LLMMessage.InputFile) = LLMMessage(LLMMessage.Role.USER, "听一下",
        contentParts = listOf(AgentContentPart.Text("听一下")), inputFiles = files.toList())
    private fun provider(server: MockWebServer, model: LLMModel = astra, instance: ProviderInstance = api): OpenAIProvider {
        val p = ProviderFactory.create(instance, "test-only", model) as OpenAIProvider
        val local = server.url("/")
        // Keep the production endpoint guards. The test client redirects every call to loopback.
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            assertEquals("api.openai.com", req.url.host)
            chain.proceed(req.newBuilder().url(local.resolve(req.url.encodedPath)!!).build())
        }.build()
        OpenAIProvider::class.java.getDeclaredField("client").apply { isAccessible = true }.set(p, client)
        return p
    }
    private fun MockWebServer.take(): RecordedRequest = requireNotNull(takeRequest(4, TimeUnit.SECONDS))
    private fun uploaded(id: String) = MockResponse().setBody("""{"id":"file-$id"}""")
    private fun done() = MockResponse().setBody("""data: {"type":"response.output_item.done","item":{"type":"video_read_call","id":"v1","status":"completed"}}

data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"ok"}]}]}}

""")
    private fun checkUpload(request: RecordedRequest, attachment: LLMMessage.InputFile) {
        assertEquals("POST", request.method)
        assertEquals("/v1/files", request.path)
        assertEquals("Bearer test-only", request.getHeader("Authorization"))
        val body = request.body
        val bytes = attachment.file.readBytes().toByteString()
        assertTrue(body.indexOf(bytes) >= 0)
        val multipart = body.readUtf8()
        for (item in listOf("user_data", "expires_after[anchor]", "created_at", "expires_after[seconds]", "3600", attachment.mime)) {
            assertTrue(item, multipart.contains(item))
        }
        assertFalse(multipart.contains(attachment.file.name))
        println("GPT_UPLOAD ${attachment.mime} bytes=${bytes.size} sha256=${bytes.sha256().hex()}")
    }

    @Test fun endpointsAndUnsupportedOverriddenFlags() {
        assertTrue(inputs.video && inputs.audio && inputs.pdf && inputs.image)
        assertTrue(GptInputs.resolve(chat.copy(providerType = ProviderType.openAIResponses), astra)!!.video)
        assertFalse(GptInputs.resolve(chat, astra)!!.audio)
        val unsupported = GptInputs.resolve(api, LLMModel.gpt55)!!.enabled(listOf("audio", "video"))
        assertEquals(listOf("text"), unsupported.modalities)
        assertFalse(GptInputs.resolve(api.copy(credentialType = ProviderCredential.oauth), astra)!!.video)
        assertNull(GptInputs.resolve(api.copy(azureMode = true), astra))
        assertNull(GptInputs.resolve(api.copy(providerType = ProviderType.openRouter), astra))
        assertNull(GptInputs.resolve(api.copy(customBaseURL = "https://api.openai.com.proxy.example/v1"), astra))
        assertNull(GptInputs.resolve(api.copy(customBaseURL = "http://api.openai.com/v1"), astra))
        assertEquals(listOf("text"), inputs.enabled(emptyList()).modalities)
        assertEquals(listOf("text", "audio"), inputs.enabled(listOf("AUDIO_INPUT")).modalities)
        assertEquals(listOf("text", "audio"), GptInputs.resolve(chat, audio)!!.modalities)
        assertFalse(GptInputs.resolve(api, audio)!!.audio)
        assertEquals(listOf("text"), ProviderFactory.create(api, "test", astra, overrides = ModelOverrides(inputModalities = emptyList())).model.effectiveInputModalities)
    }

    @Test fun catalogAndSupportedContainers() {
        val models = OpenAIModelsApi.parseModelsResponse("""{"data":[{"id":"gpt-audio-1.5"},{"id":"gpt-6.3-astra"},{"id":"gpt-realtime-2"},{"id":"gpt-4o-transcribe"}]}""", false)
        assertEquals(setOf(audio.id, astra.id), models.map { it.id }.toSet())
        assertTrue(models.all { it.hasAudioInput })
        assertFalse(models.first { it.id == audio.id }.hasImageInput)
        val voice = GptInputs.resolve(chat, audio)!!
        for (format in GptInputs.Format.entries) {
            assertEquals(format, inputs.format("clip.${format.ext}", format.mime, 16000))
            assertEquals(format, inputs.format("CLIP.${format.ext.uppercase()}", "application/octet-stream", 16000))
            assertEquals(format.ext in listOf("wav", "mp3"), voice.format("clip", format.mime) != null)
        }
        assertNull(inputs.format("name.pcm", "audio/pcm"))
        assertNull(inputs.format("name.mp4", "text/plain"))
        assertNull(inputs.format("movie.mkv", "video/x-matroska"))
    }

    @Test fun astraReceivesOriginalAudioAndVideoAlongsidePdfTextAndTools() = runBlocking {
        MockWebServer().use { server ->
            val p = provider(server)
            p.nativeSearch = NativeWebSearch.RESPONSES
            val files = listOf(file("m4a", "audio/mp4"), file("mp4", "video/mp4"), file("pdf", "application/pdf"))
            val messages = listOf(message(*files.toTypedArray()), LLMMessage(LLMMessage.Role.ASSISTANT, "ok"),
                LLMMessage(LLMMessage.Role.USER, "next"))
            files.indices.forEach { server.enqueue(uploaded("id$it")) }
            repeat(2) { server.enqueue(done()) }
            repeat(3) { server.enqueue(MockResponse()) }
            val session = GptFileSession()
            try {
                repeat(2) {
                    val output = p.streamMessage(messages, null, 500, tools = listOf(AgentToolDefinition("read", "read", emptyMap())))
                        .flowOn(session + ChatSearchScope()).toList()
                    assertEquals("ok", output.filterIsInstance<LLMStreamChunk.Text>().single().text)
                    assertTrue(output.none { it is LLMStreamChunk.ToolCallComplete })
                }
            } finally { session.close() }
            assertEquals(8, server.requestCount)
            files.forEach { checkUpload(server.take(), it) }
            repeat(2) {
                val req = server.take()
                assertEquals("/v1/responses", req.path)
                val body = JSONObject(req.body.readUtf8())
                val input = body.getJSONArray("input")
                val parts = input.getJSONObject(0).getJSONArray("content")
                assertEquals("input_audio", parts.getJSONObject(0).getString("type"))
                assertEquals("input_video_reference", parts.getJSONObject(1).getString("type"))
                assertEquals("server", parts.getJSONObject(1).getString("execution"))
                assertEquals("input_file", parts.getJSONObject(2).getString("type"))
                for (i in 0..2) assertEquals("file-id$i", parts.getJSONObject(i).getString("file_id"))
                assertEquals("听一下", parts.getJSONObject(3).getString("text"))
                assertEquals("next", input.getJSONObject(2).getString("content"))
                val tools = body.getJSONArray("tools")
                assertEquals(3, tools.length())
                assertEquals("function", tools.getJSONObject(0).getString("type"))
                assertEquals("video_read", tools.getJSONObject(1).getString("type"))
                assertEquals("server", tools.getJSONObject(1).getString("execution"))
                assertEquals("web_search", tools.getJSONObject(2).getString("type"))
                assertEquals("low", body.getJSONObject("reasoning").getString("effort"))
            }
            repeat(3) {
                val req = server.take()
                assertEquals("DELETE", req.method)
                assertEquals("/v1/files/file-id$it", req.path)
            }
        }
    }

    @Test fun chatAudioStreamsBothFilesWithoutDataUrlOrBase64InHistory() = runBlocking {
        MockWebServer().use { server ->
            val p = provider(server, audio, chat)
            val files = listOf(file("wav", "audio/wav"), file("mp3", "audio/mpeg"))
            val msg = message(*files.toTypedArray())
            val session = GptFileSession()
            server.enqueue(MockResponse().setBody("""data: {"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}

data: [DONE]

"""))
            try { p.streamMessage(listOf(msg), null, 512).flowOn(session).toList() } finally { session.close() }
            assertEquals(1, server.requestCount)
            val req = server.take()
            assertEquals("/v1/chat/completions", req.path)
            assertEquals(req.body.size, req.getHeader("Content-Length")!!.toLong())
            val content = JSONObject(req.body.readUtf8()).getJSONArray("messages").getJSONObject(0).getJSONArray("content")
            files.forEachIndexed { i, file ->
                val part = content.getJSONObject(i).getJSONObject("input_audio")
                assertEquals(file.file.extension, part.getString("format"))
                val bytes = Base64.getDecoder().decode(part.getString("data"))
                assertArrayEquals(file.file.readBytes(), bytes)
                println("GPT_BASE64 ${file.mime} bytes=${bytes.size} sha256=${bytes.toByteString().sha256().hex()}")
            }
            assertEquals("听一下", content.getJSONObject(2).getString("text"))
            assertTrue(msg.audioParts.isEmpty())
        }
    }

    @Test fun explicitAstraAudioUsesDataUrlAndDoesNotNeedAFileSession() {
        val p = OpenAIProvider("test", astra, useResponsesAPI = true)
        val msg = message().copy(audioParts = listOf(LLMMessage.AudioPart("mp3", "QUJD")))
        val body = p.buildResponsesAPIBody(listOf(msg), null, 100, true)
        val content = body.getJSONArray("input").getJSONObject(0).getJSONArray("content")
        val audio = content.getJSONObject(0)
        assertEquals("data:audio/mpeg;base64,QUJD", audio.getString("audio_url"))
        assertFalse(audio.has("file_id"))
        assertFalse(audio.has("input_audio"))
        assertFalse(body.has("tools"))
        val wrong = OpenAIProvider("test", LLMModel.gpt55, useResponsesAPI = true)
        assertThrows(LLMError.ProviderError::class.java) { wrong.buildResponsesAPIBody(listOf(msg), null, 100, true) }
    }

    @Test fun historyRehydratesOnlyExplicitOwnedUserFiles() {
        val f = file("mp4", "video/mp4")
        fun row(owner: String?, role: String = "user", relative: String = f.file.name): LLMMessage {
            val json = JSONArray().put(JSONObject().put("type", "mediaRef").put("value", JSONObject()
                .put("relativePath", relative).put("openAIInputOwner", owner).put("mimeType", "video/mp4")))
            return ChatMessageMapper.toLLMMessage(MessageEntity("id", "session", role, json.toString(), 1L, sortOrder = 1), folder.root) { null }
        }
        assertEquals(f.file.canonicalFile, row(api.id).inputFiles.single().file)
        assertTrue(row(null).inputFiles.isEmpty())
        assertTrue(row(api.id, "assistant").inputFiles.isEmpty())
        assertTrue(row(api.id, relative = "../outside.mp4").inputFiles.isEmpty())
        assertTrue(GptMedia.plan(inputs, listOf(row("other"))).isEmpty())
        assertTrue(GptMedia.plan(inputs.enabled(emptyList()), listOf(row(api.id))).isEmpty())
    }

    @Test fun failedUploadDoesNotSendTextOnlyAndDeletesEarlierUploads() = runBlocking {
        MockWebServer().use { server ->
            val p = provider(server)
            server.enqueue(uploaded("first"))
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"Invalid audio"}}"""))
            server.enqueue(MockResponse())
            val msg = message(file("mp4", "video/mp4"), file("m4a", "audio/mp4"))
            val session = GptFileSession()
            try {
                val e = runCatching { p.streamMessage(listOf(msg), null, 512).flowOn(session).toList() }.exceptionOrNull()
                assertTrue(e.toString(), e is LLMError.ProviderError && e.detail.contains("Invalid audio"))
            } finally { session.close() }
            assertEquals(3, server.requestCount)
            repeat(2) { assertEquals("/v1/files", server.take().path) }
            assertEquals("/v1/files/file-first", server.take().path)
        }
    }

    @Test fun cancelDuringFilesPost() = runBlocking {
        MockWebServer().use { server ->
            val p = provider(server)
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val msg = message(file("mp4", "video/mp4"))
            val task = launch(Dispatchers.IO) {
                val session = GptFileSession()
                try { p.streamMessage(listOf(msg), null, 512).flowOn(session).toList() } finally { session.close() }
            }
            assertEquals("/v1/files", server.take().path)
            withTimeout(3000) { task.cancelAndJoin() }
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun rawPcmRequiresRateAndMonoSampleBoundaries() {
        val source = file("pcm", "audio/pcm")
        source.file.writeBytes(ByteArray(32000))
        for (rate in listOf(null, 0, 7999, 48001)) {
            assertTrue(GptMedia.plan(inputs, listOf(message(source.copy(pcmRate = rate)))).isEmpty())
        }
        for (rate in listOf(8000, 16000, 44100, 48000)) {
            val part = GptMedia.plan(inputs, listOf(message(source.copy(pcmRate = rate)))).single()
            val json = GptMedia().fileBlock(part, "file-pcm", true)
            assertEquals("input_audio", json.getString("type"))
            assertEquals("audio/pcm", json.getJSONObject("format").getString("type"))
            assertEquals(rate, json.getJSONObject("format").getInt("sample_rate"))
        }
        source.file.appendBytes(byteArrayOf(1))
        assertThrows(LLMError.ProviderError::class.java) {
            GptMedia.plan(inputs, listOf(message(source.copy(pcmRate = 16000))))
        }
    }

    @Test fun mixedImageAudioAndVideoAndDuplicateVideoTools() {
        val p = OpenAIProvider("test", astra, useResponsesAPI = true)
        val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aQmQAAAAASUVORK5CYII=")
        val msg = message(file("mp4", "video/mp4")).copy(
            contentParts = listOf(AgentContentPart.ImageData(png, "image/png"), AgentContentPart.Text("describe")),
            audioParts = listOf(LLMMessage.AudioPart("wav", "UklGRg==")),
        )
        val media = GptMedia()
        media.parts[0] = mutableListOf(media.fileBlock(GptMedia.plan(inputs, listOf(msg)).single(), "file-video", true))
        val body = p.buildResponsesAPIBody(listOf(msg), null, 512, true, media = media)
        media.addVideoTool(body)
        assertEquals(1, body.getJSONArray("tools").length())
        val parts = body.getJSONArray("input").getJSONObject(0).getJSONArray("content")
        assertEquals(listOf("input_video_reference", "input_audio", "input_image", "input_text"),
            (0 until parts.length()).map { parts.getJSONObject(it).getString("type") })
    }

    @Test fun toolCatalogFollowsEndpointChangesAndUserOverrides() {
        fun listed(instance: ProviderInstance, modalities: List<String>? = null): String {
            val entry = ModelEntry(instance.id, astra, overrides = ModelOverrides(inputModalities = modalities))
            return com.openminis.app.offload.ModelUseManager.entryDict(entry, instance).getJSONArray("modalities").toString()
        }
        assertTrue(listed(api).contains("audio_input"))
        assertTrue(listed(api).contains("video_input"))
        assertFalse(listed(chat).contains("video_input"))
        assertFalse(listed(api, listOf("image")).contains("audio_input"))
        assertFalse(LLMModel.gpt63Astra.isVoiceInputCandidate)
        assertFalse(GptInputs.resolve(api, astra.copy(id = "gpt-6-astra"))!!.audio)
    }

    @Test fun uploadBoundsFailBeforeAnyRemoteUpload() {
        val mp4 = file("mp4", "video/mp4")
        RandomAccessFile(mp4.file, "rw").use { it.setLength(512_000_001) }
        assertThrows(LLMError.ProviderError::class.java) { GptMedia.plan(inputs, listOf(message(mp4))) }
        val pdf = file("pdf", "application/pdf")
        RandomAccessFile(pdf.file, "rw").use { it.setLength(25_000_001) }
        assertThrows(LLMError.ProviderError::class.java) { GptMedia.plan(inputs, listOf(message(pdf, pdf))) }
        val wav = file("wav", "audio/wav")
        RandomAccessFile(wav.file, "rw").use { it.setLength(100L * 1024 * 1024 + 1) }
        assertThrows(LLMError.ProviderError::class.java) { GptMedia.plan(inputs, listOf(message(wav))) }
    }

    @Test fun noChatScopeMeansNoUploadsOrServerTool() = runBlocking {
        MockWebServer().use { server ->
            val p = provider(server)
            server.enqueue(done())
            p.streamMessage(listOf(message(file("mp4", "video/mp4"))), null, 512).toList()
            assertEquals(1, server.requestCount)
            val req = server.take()
            assertEquals("/v1/responses", req.path)
            val json = req.body.readUtf8()
            assertFalse(json.contains("input_video_reference"))
            assertFalse(json.contains("video_read"))
        }
    }
}
