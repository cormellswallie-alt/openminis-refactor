package com.openminis.app.provider.openai

import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.ModelEntry
import com.openminis.app.data.model.ProviderConfig
import com.openminis.app.data.model.ProviderCredential
import com.openminis.app.data.model.ProviderInstance
import com.openminis.app.data.model.ProviderType
import com.openminis.app.data.model.effectiveInputModalities
import com.openminis.app.data.model.normalizeModalityName
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Model IDs alone do not identify an API. A relay or Codex account never gets a Files upload. */
internal data class GptInputs(
    val instanceId: String,
    val modelId: String,
    val responses: Boolean,
    val direct: Boolean,
    val image: Boolean,
    val pdf: Boolean,
    val audio: Boolean,
    val video: Boolean,
    val relay: Boolean = false,
) {
    val audioModel get() = isChatAudio(modelId)
    val astra get() = modelId == ASTRA || relay
    // Do not replay official Files attachments if the same instance switches to a relay.
    val attachmentOwner get() = if (relay) "astra-inline:$instanceId" else instanceId
    val modalities get() = buildList {
        add("text")
        if (image) add("image")
        if (pdf) add("pdf")
        if (audio) add("audio")
        if (video) add("video")
    }

    fun enabled(overrides: List<String>?): GptInputs {
        val active = overrides?.map { it.normalizeModalityName() } ?: return this
        return copy(image = image && "image" in active, pdf = pdf && "pdf" in active,
            audio = audio && "audio" in active, video = video && "video" in active)
    }

    fun applyTo(model: LLMModel): LLMModel = model.copy(
        inputModalities = modalities,
        reasoningEffortValues = if (astra) ASTRA_EFFORTS else model.reasoningEffortValues,
        supportsReasoning = if (audioModel) false else model.supportsReasoning ?: true.takeIf { astra },
        contextWindow = model.contextWindow ?: when {
            astra -> LLMModel.gpt63Astra.contextWindow
            audioModel -> LLMModel.gptAudio15.contextWindow
            else -> null
        },
        maxOutputTokens = model.maxOutputTokens ?: when {
            astra -> LLMModel.gpt63Astra.maxOutputTokens
            audioModel -> LLMModel.gptAudio15.maxOutputTokens
            else -> null
        },
    )

    /** Return only supported containers. Unknown codecs remain ordinary workspace files. */
    fun format(name: String, mime: String, pcmRate: Int? = null): Format? {
        val type = mime.substringBefore(';').trim().lowercase()
        val ext = name.substringAfterLast('.', "").lowercase()
        val generic = type in setOf("", "application/octet-stream", "binary/octet-stream", "*/*")
        return when {
            pdf && (type == "application/pdf" || generic && ext == "pdf") -> Format.PDF
            video && (type == "video/mp4" || (generic || type == "video/*") && ext == "mp4") -> Format.MP4
            audio && (generic || type.startsWith("audio/") || type == "application/ogg") -> {
                val fmt = when (type) {
                    "audio/wav", "audio/wave", "audio/x-wav", "audio/vnd.wave" -> Format.WAV
                    "audio/mp3", "audio/mpeg", "audio/x-mp3" -> Format.MP3
                    "audio/x-m4a", "audio/m4a", "audio/mp4" -> Format.M4A
                    "audio/ogg", "application/ogg" -> Format.OGG
                    "audio/pcm", "audio/x-pcm" -> Format.PCM
                    "audio/webm" -> Format.WEBM
                    else -> if (generic || type == "audio/*") Format.audio(ext) else null
                }
                fmt?.takeIf { (responses || it == Format.WAV || it == Format.MP3) &&
                    (it != Format.PCM || pcmRate != null && pcmRate in 8000..48000) }
            }
            else -> null
        }
    }

    enum class Format(val kind: String, val mime: String, val ext: String) {
        WAV("audio", "audio/wav", "wav"), MP3("audio", "audio/mpeg", "mp3"),
        M4A("audio", "audio/mp4", "m4a"), OGG("audio", "audio/ogg", "ogg"),
        WEBM("audio", "audio/webm", "webm"), MP4("video", "video/mp4", "mp4"),
        PCM("audio", "audio/pcm", "pcm"), PDF("pdf", "application/pdf", "pdf");
        companion object {
            fun audio(format: String) = entries.firstOrNull {
                it.kind == "audio" && (it.ext == format || it.mime == format)
            }
        }
    }

    companion object {
        const val ASTRA = "gpt-6.3-astra"
        val ASTRA_EFFORTS get() = LLMModel.gpt63Astra.reasoningEffortValues
        private val chatAudio = setOf("gpt-audio-1.5", "gpt-audio", "gpt-audio-2025-08-28",
            "gpt-audio-mini", "gpt-audio-mini-2025-12-15", "gpt-4o-audio", "gpt-4o-mini-audio")
        fun isChatAudio(id: String) = id.lowercase() in chatAudio
        fun official(url: String) = endpoint(url, "api.openai.com")
        fun relayAstra(url: String, id: String) = id.trim().lowercase() in setOf(ASTRA, "astra6.3", "astra-6.3") &&
            endpoint(url, "api.kbsfdxc.net")

        private fun endpoint(url: String, host: String): Boolean {
            val base = url.toHttpUrlOrNull() ?: return false
            return base.isHttps && base.host == host && base.port == 443 &&
                base.username.isEmpty() && base.password.isEmpty() && base.query == null &&
                base.fragment == null && base.encodedPath.trimEnd('/') == "/v1"
        }

        fun forEntry(instance: ProviderInstance?, entry: ModelEntry): GptInputs? =
            resolve(instance, entry.baseModel)?.enabled(entry.overrides.inputModalities)

        fun from(config: ProviderConfig, entryId: String?): GptInputs? {
            val entry = config.modelEntries.firstOrNull { it.id == entryId } ?: return null
            val instance = config.instances.firstOrNull { it.id == entry.providerInstanceId }
            return forEntry(instance, entry)
        }

        fun resolve(instance: ProviderInstance?, model: LLMModel): GptInputs? {
            val i = instance ?: return null
            if (i.providerType != ProviderType.openAI && i.providerType != ProviderType.openAIResponses || i.azureMode) return null
            val url = i.effectiveBaseURL ?: "https://api.openai.com/v1"
            val id = model.id.trim().lowercase()
            if (i.credentialType == ProviderCredential.apiKey && relayAstra(url, id) &&
                (i.useResponsesAPI || i.providerType == ProviderType.openAIResponses)) {
                return GptInputs(i.id, id, responses = true, direct = true, image = true, pdf = false,
                    audio = true, video = true, relay = true)
            }
            if (!official(url)) return null
            val voice = isChatAudio(id)
            val vision = id.startsWith("gpt-4o") || id.startsWith("gpt-4.1") || id.startsWith("gpt-4-turbo") ||
                id.startsWith("gpt-5") || id.startsWith("gpt-6")
            if (!voice && (!id.startsWith("gpt-") || listOf("-transcribe", "-tts", "-image", "-realtime", "-live").any { it in id })) return null
            val direct = i.credentialType == ProviderCredential.apiKey
            val responses = i.useResponsesAPI || i.providerType == ProviderType.openAIResponses
            val multimedia = direct && responses && id == ASTRA
            val visual = !voice && (vision || (!direct && "image" in model.effectiveInputModalities.orEmpty())) &&
                !id.contains("-audio") && !id.contains("-instruct")
            return GptInputs(i.id, id, responses, direct, visual, direct && visual,
                multimedia || (direct && !responses && voice), multimedia)
        }
    }
}
