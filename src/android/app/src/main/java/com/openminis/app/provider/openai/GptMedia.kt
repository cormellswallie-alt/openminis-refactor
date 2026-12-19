package com.openminis.app.provider.openai

import com.openminis.app.data.model.LLMError
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.provider.openai.GptInputs.Format
import com.openminis.app.provider.JSON_MEDIA_TYPE
import com.openminis.app.provider.JsonRequestBody
import okhttp3.RequestBody
import com.openminis.app.provider.writeJsonRange
import okio.BufferedSink
import okio.utf8Size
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
    private data class Payload(val file: File, val bytes: Long)
    private val payloads = linkedMapOf<String, Payload>()
    private var inlineBytes = 0L
    private fun marker(file: File): String {
        val key = "openminis_${UUID.randomUUID()}"
        payloads[key] = Payload(file, file.length())
        return key
    }

    private fun dataUrl(file: File, mime: String): String {
        val prefix = "data:$mime;base64,"
        val bytes = file.length()
        if (bytes <= 0) throw LLMError.ProviderError("Missing audio or video data")
        inlineBytes += prefix.length + 4L * ((bytes + 2L) / 3L)
        if (inlineBytes > 50L * 1024 * 1024) {
            throw LLMError.ProviderError("Inline audio and frames exceed 50 MiB. Shorten the recording or start a new chat.")
        }
        return prefix + marker(file)
    }

    private fun audioUrl(file: File, format: Format, rate: Int? = null): JSONObject {
        val item = JSONObject().put("type", "input_audio").put("audio_url", dataUrl(file, format.mime))
        if (format == Format.PCM) item.put("format", JSONObject().put("type", format.mime).put("sample_rate", requireNotNull(rate)))
        return item
    }

    fun addRelay(part: Part, video: AstraClip?) {
        val items = parts.getOrPut(part.index) { mutableListOf() }
        if (part.format.kind == "audio") {
            items.add(audioUrl(part.source.file, part.format, part.source.pcmRate))
            return
        }
        if (part.format != Format.MP4 || video == null || video.frames.isEmpty()) {
            throw LLMError.ProviderError("No readable MP4 video frames")
        }
        fun caption(text: String) = JSONObject().put("type", "input_text").put("text", text)
        items.add(caption("Video (${video.durationMs} ms). " + if (video.sound != null) {
            "Original soundtrack followed by timestamped frames."
        } else "No audio track. Timestamped frames follow."))
        video.sound?.let { items.add(audioUrl(it.file, it.format)) }
        for ((time, jpeg) in video.frames) {
            items.add(caption("Frame at $time ms"))
            items.add(JSONObject().put("type", "input_image").put("image_url", dataUrl(jpeg, "image/jpeg")))
        }
        items.add(caption("End of video."))
    }
    private var video = false

    fun inlineAudio(part: Part): JSONObject {
        return chatAudio(marker(part.source.file), part.format.ext)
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

    // Encode inline media directly into the HTTP body to keep long
    // recordings out of the transcript, JSONObject, debug logs and contiguous heap buffers.
    fun requestBody(json: String): RequestBody {
        if (payloads.isEmpty()) return JsonRequestBody(json)
        val starts = IntArray(payloads.size)
        var offset = 0
        var size = 0L
        for ((index, entry) in payloads.entries.withIndex()) {
            val (marker, part) = entry
            val start = json.indexOf(marker, offset)
            if (start < 0 || !json.startsWith("\"", start + marker.length)) {
                throw LLMError.ProviderError("Custom request body replaced media input")
            }
            starts[index] = start
            size += json.utf8Size(offset, start) + 4 * ((part.bytes + 2) / 3)
            offset = start + marker.length
        }
        size += json.utf8Size(offset, json.length)
        return object : RequestBody() {
            override fun contentType() = JSON_MEDIA_TYPE
            override fun contentLength() = size
            override fun writeTo(sink: BufferedSink) {
                var from = 0
                for ((index, entry) in payloads.entries.withIndex()) {
                    val (marker, part) = entry
                    sink.writeJsonRange(json, from, starts[index])
                    from = starts[index] + marker.length
                    val out = object : FilterOutputStream(sink.outputStream()) {
                        override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
                        override fun close() = Unit
                    }
                    Base64.getEncoder().wrap(out).use { encoded ->
                        part.file.inputStream().use {
                            if (it.copyTo(encoded, 64 * 1024) != part.bytes) throw java.io.IOException("Attachment size changed")
                        }
                    }
                }
                sink.writeJsonRange(json, from, json.length)
            }
        }
    }

    companion object {
        val EMPTY = GptMedia()
        fun plan(inputs: GptInputs, messages: List<LLMMessage>): List<Part> = buildList {
            if (!inputs.direct) return@buildList
            var pdfBytes = 0L
            for ((index, msg) in messages.withIndex()) {
                if (msg.role != LLMMessage.Role.USER) continue
                for (file in msg.inputFiles) {
                    if (file.instanceId != inputs.attachmentOwner) continue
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
            val relay = responses && GptInputs.relayAstra(dialect.basePath, modelId)
            for (audio in msg.audioParts) {
                if ((!GptInputs.official(dialect.basePath) && !relay) || dialect.isAzure || dialect.isOAuth) {
                    array.put(chatAudio(audio.base64Data, audio.format))
                    continue
                }
                val format = Format.audio(audio.format.lowercase())
                if (msg.role != LLMMessage.Role.USER || format == null || format == Format.PCM) throw LLMError.ProviderError("Invalid GPT audio input")
                if (responses && (modelId == GptInputs.ASTRA || relay)) {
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
