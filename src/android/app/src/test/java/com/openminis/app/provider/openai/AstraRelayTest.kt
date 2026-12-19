package com.openminis.app.provider.openai

import com.openminis.app.data.model.*
import com.openminis.app.provider.ChatSearchScope
import com.openminis.app.provider.ProviderFactory
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit

class AstraRelayTest {
    @get:Rule val folder = TemporaryFolder()
    private val host = "https://api.kbsfdxc.net/v1"
    private val api = ProviderInstance("relay", "Relay", ProviderType.openAI, ProviderCredential.apiKey,
        customBaseURL = host, useResponsesAPI = true)
    private val model = LLMModel.gpt63Astra.copy(provider = "Custom", inputModalities = listOf("image"))
    private val inputs = GptInputs.resolve(api, model)!!
    private val fixtures = System.getenv("ASTRA_TEST_MEDIA")?.let(::File)
    private fun sample(name: String): File = fixtures?.let { File(it, name).also { f -> check(f.isFile) } }
        ?: folder.newFile(name).apply { writeBytes(ByteArray(3077) { (it * 19).toByte() }) }
    private fun attachment(file: File, mime: String) = LLMMessage.InputFile(file, file.name, mime, inputs.attachmentOwner)
    private fun wire(server: MockWebServer, modelId: String): OpenAIProvider {
        val p = ProviderFactory.create(api, "fixture", model.copy(id = modelId)) as OpenAIProvider
        val local = server.url("/")
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            assertEquals("$host/responses", req.url.toString())
            chain.proceed(req.newBuilder().url(local.resolve(req.url.encodedPath)!!).build())
        }.build()
        OpenAIProvider::class.java.getDeclaredField("client").apply { isAccessible = true }.set(p, client)
        return p
    }
    private fun answer() = MockResponse().setBody("""data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"ok"}]}]}}

""")
    private fun body(server: MockWebServer, name: String): JSONObject {
        val req = requireNotNull(server.takeRequest(4, TimeUnit.SECONDS))
        assertEquals("/v1/responses", req.path)
        assertEquals(req.body.size, req.getHeader("Content-Length")!!.toLong())
        val raw = req.body.readByteArray()
        fixtures?.let { File(it, "$name.json").writeBytes(raw) }
        val text = raw.toString(Charsets.UTF_8)
        for (s in listOf("file_id", "openminis_", "video_read", "input_video_reference")) assertFalse(s, text.contains(s))
        val body = JSONObject(text)
        assertEquals("gpt-6.3-astra", body.getString("model"))
        assertEquals("low", body.getJSONObject("reasoning").getString("effort"))
        assertTrue(body.getBoolean("stream"))
        return body
    }
    private fun checkUrl(value: String, expected: File, mime: String) {
        assertTrue(value.startsWith("data:$mime;base64,"))
        assertArrayEquals(expected.readBytes(), Base64.getDecoder().decode(value.substringAfter(',')))
    }

    @Test fun onlyTheRequestedRelayResponsesAndAstra() {
        assertTrue(inputs.relay && inputs.audio && inputs.video && inputs.image && !inputs.pdf)
        assertFalse(inputs.enabled(listOf("image")).video)
        assertFalse(inputs.enabled(listOf("image")).audio)
        for (id in listOf("gpt-6.3-astra", "astra6.3", "astra-6.3")) {
            assertTrue(GptInputs.resolve(api.copy(providerType = ProviderType.openAIResponses, useResponsesAPI = false), model.copy(id = id))!!.video)
        }
        assertNull(GptInputs.resolve(api, model.copy(id = "gpt-6-astra")))
        assertNull(GptInputs.resolve(api.copy(useResponsesAPI = false), model))
        assertNull(GptInputs.resolve(api.copy(credentialType = ProviderCredential.oauth), model))
        assertNull(GptInputs.resolve(api.copy(azureMode = true), model))
        for (url in listOf("http://api.kbsfdxc.net/v1", "https://api.kbsfdxc.net.example.com/v1", "$host/other")) {
            assertNull(GptInputs.resolve(api.copy(customBaseURL = url), model))
        }
        val f = attachment(sample("phrase.wav"), "audio/wav")
        val m = LLMMessage(LLMMessage.Role.USER, "", inputFiles = listOf(f.copy(instanceId = api.id)))
        assertTrue(GptMedia.plan(inputs, listOf(m)).isEmpty())
        val official = GptInputs.resolve(api.copy(customBaseURL = null), model)!!
        assertTrue(GptMedia.plan(official, listOf(m.copy(inputFiles = listOf(f)))).isEmpty())
        assertFalse(official.relay)
    }

    @Test fun sendRawAudioUsingAppRequest() = runBlocking {
        MockWebServer().use { server ->
            val p = wire(server, "astra6.3")
            val file = sample("phrase.wav")
            val msg = LLMMessage(LLMMessage.Role.USER, "What number is spoken? Return only the digits.",
                inputFiles = listOf(attachment(file, "audio/wav")))
            val session = GptFileSession()
            server.enqueue(answer())
            try {
                p.streamMessage(listOf(msg), "Answer briefly.", 500).flowOn(session + ChatSearchScope()).toList()
            } finally { session.close() }
            val parts = body(server, "audio-request").getJSONArray("input").getJSONObject(0).getJSONArray("content")
            assertEquals("input_audio", parts.getJSONObject(0).getString("type"))
            checkUrl(parts.getJSONObject(0).getString("audio_url"), file, "audio/wav")
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun soundtrackTimedFramesAndCleanupAcrossToolTurns() = runBlocking {
        MockWebServer().use { server ->
            val p = wire(server, GptInputs.ASTRA)
            val clip = sample("clip.mp4")
            val audio = sample("sound.m4a")
            val times = AstraClip.timestamps(7000)
            val frames = times.mapIndexed { i, t -> t to sample("frame${(i+1).toString().padStart(2, '0')}.jpg") }
            var count = 0
            lateinit var temp: File
            val session = GptFileSession { source, dir, _ ->
                assertEquals(clip, source)
                count++
                temp = dir
                AstraClip(7000, AstraClip.Sound(audio.copyTo(File(dir, "sound.m4a")), GptInputs.Format.M4A), frames)
            }
            val prompt = "What is the spoken number? Describe the first and last object colors and positions. Answer in one line."
            val msg = LLMMessage(LLMMessage.Role.USER, prompt, contentParts = listOf(AgentContentPart.Text(prompt)),
                inputFiles = listOf(attachment(clip, "video/mp4")))
            repeat(2) { server.enqueue(answer()) }
            try {
                repeat(2) {
                    p.streamMessage(listOf(msg), "Answer briefly.", 500).flowOn(session + ChatSearchScope()).toList()
                    val items = body(server, "video-request").getJSONArray("input").getJSONObject(0).getJSONArray("content")
                    checkUrl(items.getJSONObject(1).getString("audio_url"), audio, "audio/mp4")
                    frames.forEachIndexed { i, (ms, jpeg) ->
                        assertEquals("Frame at $ms ms", items.getJSONObject(2+2*i).getString("text"))
                        checkUrl(items.getJSONObject(3+2*i).getString("image_url"), jpeg, "image/jpeg")
                    }
                }
            } finally { session.close() }
            assertEquals(1, count)
            assertFalse(temp.exists())
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun samplingAndFailedExtractionCannotSilentlyDropVideo() = runBlocking {
        assertEquals(listOf(0L), AstraClip.timestamps(1))
        val times = AstraClip.timestamps(1_200_000L)
        assertEquals(24, times.size)
        assertTrue(times.first() < 50_000 && times.last() > 1_150_000)
        val f = sample("clip.mp4")
        lateinit var dir: File
        val session = GptFileSession { _, root, _ ->
            dir = root
            File(dir, "partial").writeText("partial")
            throw LLMError.ProviderError("bad audio track")
        }
        val p = ProviderFactory.create(api, "fixture", model) as OpenAIProvider
        val msg = LLMMessage(LLMMessage.Role.USER, "", inputFiles = listOf(attachment(f, "video/mp4")))
        try {
            val result = runCatching { session.prepare(p, listOf(msg), this) }
            assertTrue(result.exceptionOrNull() is LLMError.ProviderError)
        } finally { session.close() }
        assertFalse(dir.exists())
    }

    @Test fun explicitSubcallUsesResponsesDataUrlForThisRelayOnly() {
        val p = ProviderFactory.create(api, "fixture", model) as OpenAIProvider
        val msg = LLMMessage(LLMMessage.Role.USER, "Listen", audioParts = listOf(LLMMessage.AudioPart("wav", "QUJD")))
        val body = p.buildResponsesAPIBody(listOf(msg), null, 100, true)
        assertEquals("data:audio/wav;base64,QUJD", body.getJSONArray("input").getJSONObject(0).getJSONArray("content").getJSONObject(0).getString("audio_url"))
    }
}
