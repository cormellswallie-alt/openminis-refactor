package com.openminis.app.provider.openai

import com.openminis.app.data.model.LLMError
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.provider.openai.GptInputs.Format
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FilterOutputStream
import java.util.Base64
import java.util.UUID

/** Prepared parts are indexed by the source message, never by the last user/tool result. */
internal class GptMedia {
    data class Part(val index: Int, val source: LLMMessage.InputFile, val format: Format, val size: Long, val inline: Boolean)
    val parts = mutableMapOf<Int, MutableList<JSONObject>>()
    private val audioFiles = linkedMapOf<String, Part>()
    private var video = false

    fun inlineAudio(part: Part): JSONObject {
        val key = "openminis_${UUID.randomUUID()}"
        audioFiles[key] = part
        return chatAudio(key, part.format.ext)
    }

    fun fileBlock(part: Part, id: String, responses: Boolean): JSONObject = when (part.format) {
        Format.MP4 -> {
            video = true
            JSONObject().put("type", "input_video_reference").put("execution", "server").put("file_id", id)
        }
        Format.PCM -> JSONObject().put("type", "input_audio").put("file_id", id)
            .put("format", JSONObject().put("type", "audio/pcm").put("sample_rate", requireNotNull(part.source.pcmRate)))
        Format.PDF -> if (responses) JSONObject().put("type", "input_file").put("file_id", id)
            else JSONObject().put("type", "file").put("file", JSONObject().put("file_id", id))
        else -> JSONObject().put("type", "input_audio").put("file_id", id)
    }

    fun addVideoTool(body: JSONObject) {
        if (!video) return
        val tools = body.optJSONArray("tools") ?: JSONArray().also { body.put("tools", it) }
        for (i in 0 until tools.length()) {
            val tool = tools.optJSONObject(i) ?: continue
            if (tool.optString("type") == "video_read") {
                tool.put("execution", "server")
                return
            }
        }
        tools.put(JSONObject().put("type", "video_read").put("execution", "server"))
    }

    // Chat Completions requires base64. Encode directly into the HTTP body to keep long
    // recordings out of the transcript, JSONObject, debug logs and contiguous heap buffers.
    fun streamAudio(request: Request, json: String): Request {
        if (audioFiles.isEmpty()) return request
        val chunks = ArrayList<ByteArray>()
        var offset = 0
        var size = 0L
        for ((marker, part) in audioFiles) {
            val start = json.indexOf("\"$marker\"", offset) + 1
            if (start == 0) throw LLMError.ProviderError("Custom request body replaced audio input")
            val prefix = json.substring(offset, start).toByteArray()
            chunks.add(prefix)
            size += prefix.size + 4 * ((part.size + 2) / 3)
            offset = start + marker.length
        }
        val tail = json.substring(offset).toByteArray()
        size += tail.size
        val body = object : RequestBody() {
            override fun contentType() = request.body?.contentType()
            override fun contentLength() = size
            override fun writeTo(sink: BufferedSink) {
                for ((index, part) in audioFiles.values.withIndex()) {
                    sink.write(chunks[index])
                    val out = object : FilterOutputStream(sink.outputStream()) {
                        override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
                        override fun close() = Unit
                    }
                    Base64.getEncoder().wrap(out).use { encoded ->
                        part.source.file.inputStream().use { it.copyTo(encoded, 64 * 1024) }
                    }
                }
                sink.write(tail)
            }
        }
        return request.newBuilder().post(body).build()
    }

    companion object {
        val EMPTY = GptMedia()
        fun plan(inputs: GptInputs, messages: List<LLMMessage>): List<Part> = buildList {
            if (!inputs.direct) return@buildList
            var pdfBytes = 0L
            for ((index, msg) in messages.withIndex()) {
                if (msg.role != LLMMessage.Role.USER) continue
                for (file in msg.inputFiles) {
                    if (file.instanceId != inputs.instanceId) continue
                    val format = inputs.format(file.name, file.mime, file.pcmRate) ?: continue
                    val bytes = file.file.length()
                    if (bytes == 0L) throw LLMError.ProviderError("Empty or missing attachment (${file.name})")
                    when (format) {
                        Format.PDF -> {
                            pdfBytes += bytes
                            if (bytes >= 50_000_000 || pdfBytes > 50_000_000) throw LLMError.ProviderError("PDF input exceeds 50 MB")
                        }
                        Format.PCM -> {
                            if (bytes % 2 != 0L || bytes > 1200L * 2 * requireNotNull(file.pcmRate) || bytes > 100L * 1024 * 1024) {
                                throw LLMError.ProviderError("Invalid PCM length or clip over 20 minutes / 100 MiB")
                            }
                        }
                        Format.MP4 -> if (bytes > 512_000_000) throw LLMError.ProviderError("Video exceeds 512 MB")
                        else -> if (inputs.responses) {
                            if (bytes > 100L * 1024 * 1024) throw LLMError.ProviderError("Audio exceeds 100 MiB")
                            if (durationMs(file.file) > 1_200_000L) throw LLMError.ProviderError("Audio exceeds 20 minutes")
                        }
                    }
                    add(Part(index, file, format, bytes, !inputs.responses && format.kind == "audio"))
                }
            }
        }

        private fun durationMs(file: File): Long = try {
            val reader = android.media.MediaMetadataRetriever()
            try {
                reader.setDataSource(file.absolutePath)
                reader.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            } finally { reader.release() }
        } catch (_: Exception) { 0L } // Let the server validate containers Android cannot probe.

        fun chatAudio(data: String, format: String): JSONObject = JSONObject().put("type", "input_audio")
            .put("input_audio", JSONObject().put("data", data).put("format", format))

        fun addAudio(array: JSONArray, msg: LLMMessage, dialect: OpenAIVendorDialect, modelId: String, responses: Boolean) {
            for (audio in msg.audioParts) {
                if (!GptInputs.official(dialect.basePath) || dialect.isAzure || dialect.isOAuth) {
                    array.put(chatAudio(audio.base64Data, audio.format))
                    continue
                }
                val format = Format.audio(audio.format.lowercase())
                if (msg.role != LLMMessage.Role.USER || format == null || format == Format.PCM) throw LLMError.ProviderError("Invalid GPT audio input")
                if (responses && modelId == GptInputs.ASTRA) {
                    val prefix = "data:${format.mime};base64,"
                    if (audio.base64Data.length > 50 * 1024 * 1024 - prefix.length) throw LLMError.ProviderError("Inline audio exceeds 50 MiB")
                    array.put(JSONObject().put("type", "input_audio").put("audio_url", prefix + audio.base64Data))
                } else if (!responses && GptInputs.isChatAudio(modelId) && (format == Format.WAV || format == Format.MP3)) {
                    array.put(chatAudio(audio.base64Data, format.ext))
                } else throw LLMError.ProviderError("Unsupported audio input for $modelId and this endpoint")
            }
        }
    }
}
