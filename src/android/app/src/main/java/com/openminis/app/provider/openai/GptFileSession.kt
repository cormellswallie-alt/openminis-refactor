package com.openminis.app.provider.openai

import com.openminis.app.data.model.LLMError
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.provider.cancelCallOnStop
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** One agent run, including local tool calls and retries. Never persist remote IDs. */
internal class GptFileSession(
    private val extract: (File, File, CoroutineScope) -> AstraClip = AstraClip.Companion::readAndroidClip,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<GptFileSession>
    val responses = ResponsesRun()
    private data class Upload(val client: OkHttpClient, val delete: Request, val id: String, val created: Long)
    private data class Source(val owner: OpenAIProvider, val file: File, val bytes: Long, val modified: Long)
    private val uploaded = mutableMapOf<Source, Upload>()
    private val cleanup = mutableListOf<Upload>()
    private val clips = mutableMapOf<Source, AstraClip>()
    private var clipDir: File? = null

    suspend fun prepare(
        provider: OpenAIProvider, messages: List<LLMMessage>, scope: CoroutineScope,
    ): GptMedia {
        val inputs = provider.gptInputs ?: return GptMedia.EMPTY
        val validEndpoint = if (inputs.relay) GptInputs.relayAstra(provider.basePath, provider.model.id)
            else GptInputs.official(provider.basePath)
        if (!inputs.direct || !validEndpoint || provider.absoluteEndpointOverride != null ||
            provider.isAzure || inputs.modelId != provider.model.id.lowercase() ||
            inputs.responses == provider.streamTextIsMonolithic || messages.none { it.inputFiles.isNotEmpty() }) {
            return GptMedia.EMPTY
        }
        val parts = GptMedia.plan(inputs, messages)
        if (parts.isEmpty()) return GptMedia.EMPTY
        val result = GptMedia()
        for (part in parts) {
            scope.ensureActive()
            if (inputs.relay) {
                val clip = if (part.format == GptInputs.Format.MP4) {
                    val file = part.source.file
                    val key = Source(provider, file, part.size, file.lastModified())
                    clips.getOrPut(key) {
                        val root = clipDir ?: java.nio.file.Files.createTempDirectory("astra-video-").toFile().also { clipDir = it }
                        extract(file, root, scope)
                    }
                } else null
                result.addRelay(part, clip)
                continue
            }
            val block = if (part.inline) result.inlineAudio(part) else {
                val file = part.source.file
                val key = Source(provider, file, part.size, file.lastModified())
                val cached = uploaded[key]?.takeIf { System.nanoTime() - it.created < TimeUnit.MINUTES.toNanos(55) }
                val record = cached ?: upload(provider, part, scope).also {
                    cleanup.add(it)
                    uploaded[key] = it
                }
                result.fileBlock(part, record.id, inputs.responses)
            }
            result.parts.getOrPut(part.index) { mutableListOf() }.add(block)
        }
        return result
    }

    private suspend fun upload(provider: OpenAIProvider, part: GptMedia.Part, scope: CoroutineScope): Upload {
        val file = part.source.file
        val content = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("purpose", "user_data")
            .addFormDataPart("expires_after[anchor]", "created_at")
            .addFormDataPart("expires_after[seconds]", "3600")
            .addFormDataPart("file", "attachment.${part.format.ext}", file.asRequestBody(part.format.mime.toMediaType()))
            .build()
        val files = "${provider.basePath.trimEnd('/')}/files"
        val request = Request.Builder().url(files).post(content)
            .header("Authorization", "Bearer ${provider.getToken()}")
        for ((name, value) in provider.modelOverrides?.customHeaders.orEmpty()) {
            if (name.equals("OpenAI-Project", true) || name.equals("OpenAI-Organization", true)) request.header(name, value)
        }
        val client = provider.client.newBuilder().followRedirects(false).callTimeout(15, TimeUnit.MINUTES).build()
        val started = System.nanoTime()
        val call = client.newCall(request.build())
        scope.cancelCallOnStop(call)
        val id = try {
            call.execute().use { response -> uploadedId(provider, response) }
        } catch (e: IOException) {
            scope.ensureActive()
            throw LLMError.NetworkError(e)
        }
        return Upload(client, request.url("$files/$id").delete().build(), id, started)
    }

    private fun uploadedId(provider: OpenAIProvider, response: Response): String {
        val text = response.body?.string().orEmpty()
        if (!response.isSuccessful) throw provider.mapHttpError(response.code, text)
        val id = runCatching { JSONObject(text).optString("id", "") }.getOrDefault("")
        if (!Regex("file[-_][A-Za-z0-9_-]{1,128}").matches(id)) {
            throw LLMError.ProviderError("OpenAI Files did not return a valid file ID")
        }
        return id
    }

    suspend fun close() {
        responses.clear()
        if (cleanup.isEmpty() && clipDir == null) return
        withContext(NonCancellable + Dispatchers.IO) {
            clipDir?.deleteRecursively()
            clipDir = null
            clips.clear()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            for (record in cleanup) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) break
                try {
                    val call = record.client.newCall(record.delete)
                    call.timeout().timeout(remaining, TimeUnit.NANOSECONDS)
                    call.execute().close()
                } catch (_: IOException) {
                    // Server expiry still applies on cancellation, disconnect or process death.
                }
            }
            cleanup.clear()
            uploaded.clear()
        }
    }
}
