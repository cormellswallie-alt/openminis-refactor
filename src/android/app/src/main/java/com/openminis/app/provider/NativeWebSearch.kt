package com.openminis.app.provider

import com.openminis.app.data.model.ProviderCredential
import com.openminis.app.data.model.ProviderInstance
import com.openminis.app.data.model.ProviderType
import java.net.URI
import org.json.JSONArray
import org.json.JSONObject

/** Only explicit, known API endpoints. Never infer wire format from a relay model's name. */
internal enum class NativeWebSearch(val label: String, private val type: String) {
    RESPONSES("OpenAI", "web_search"),
    XAI("xAI", "web_search"),
    CLAUDE("Claude", "web_search_20250305"),
    GEMINI("Google Search", "googleSearch"),
    ROUTER("OpenRouter", "openrouter:web_search"),
    QWEN("DashScope", "enable_search"),
    QWEN_RESPONSES("DashScope", "web_search"),
    DEEPSEEK("DeepSeek", "deepseek_web_search"),
    DEEPSEEK_MESSAGES("DeepSeek", "deepseek_web_search"),
    GLM("GLM", "web_search");

    fun applyTo(body: JSONObject) {
        if (this == QWEN) {
            if (!body.has(type)) body.put(type, true)
            return
        }
        val tools = body.optJSONArray("tools") ?: JSONArray().also { body.put("tools", it) }
        for (i in 0 until tools.length()) {
            val item = tools.optJSONObject(i) ?: continue
            val t = item.optString("type")
            if (t == type || (this == GEMINI && (item.has(type) || item.has("google_search"))) ||
                (this == CLAUDE && item.optString("name") == "web_search") ||
                (this == RESPONSES && t.startsWith("web_search_preview"))) return
        }
        val tool = JSONObject().put("type", type)
        when (this) {
            DEEPSEEK_MESSAGES -> tool.put("name", type)
            CLAUDE -> tool.put("name", "web_search").put("max_uses", 3)
            GLM -> tool.put("web_search", JSONObject().put("enable", true))
            GEMINI -> {
                tools.put(JSONObject().put(type, JSONObject()))
                val config = body.optJSONObject("toolConfig") ?: JSONObject().also { body.put("toolConfig", it) }
                config.put("includeServerSideToolInvocations", true)
                return
            }
            else -> Unit
        }
        tools.put(tool)
    }

    companion object {
        fun active(provider: LLMProvider): NativeWebSearch? = when (provider) {
            is com.openminis.app.provider.openai.OpenAIProvider -> provider.nativeSearch
            is com.openminis.app.provider.anthropic.AnthropicProvider -> provider.nativeSearch
            is com.openminis.app.provider.gemini.GeminiProvider -> provider.nativeSearch
            else -> null
        }

        fun resolve(instance: ProviderInstance?, modelId: String): NativeWebSearch? {
            val i = instance ?: return null
            val model = modelId.trim().lowercase().substringAfterLast('/')
            if (model.isEmpty() || i.azureMode || i.credentialType != ProviderCredential.apiKey ||
                listOf("embedding", "image-", "-image", "tts", "realtime", "-audio").any { it in model }) return null
            val custom = i.customBaseURL?.trim()?.takeIf { it.isNotEmpty() }
            val host = if (custom == null) null else runCatching {
                val uri = URI(custom)
                if (uri.scheme != "https" || uri.userInfo != null) return null
                uri.host?.lowercase() ?: return null
            }.getOrNull() ?: return null
            val responses = i.useResponsesAPI || i.providerType == ProviderType.openAIResponses
            return when (i.providerType) {
                ProviderType.anthropic -> if (host == "api.deepseek.com" && model == "deepseek-flash") DEEPSEEK_MESSAGES else if ((host == null || host == "api.anthropic.com" || host in dashScope) &&
                    (model.startsWith("claude-") || (host in dashScope && model.startsWith("qwen")))) CLAUDE else null
                ProviderType.gemini -> if ((host == null || host == "generativelanguage.googleapis.com") &&
                    model.startsWith("gemini-3")) GEMINI else null
                ProviderType.openRouter -> ROUTER
                ProviderType.xAI -> if ((host == null || host == "api.x.ai") && model.startsWith("grok-")) XAI else null
                ProviderType.openAI, ProviderType.openAIResponses -> when {
                    (host == null || host == "api.openai.com") && responses &&
                        (model.startsWith("gpt-") || model.startsWith("o3") || model.startsWith("o4")) -> RESPONSES
                    host == "api.deepseek.com" && model == "deepseek-flash" -> DEEPSEEK
                    host == "api.x.ai" && responses && model.startsWith("grok-") -> XAI
                    host == "openrouter.ai" && !responses -> ROUTER
                    host in dashScope && model.startsWith("qwen") -> if (responses) QWEN_RESPONSES else QWEN
                    (host == "api.z.ai" || host == "open.bigmodel.cn") && !responses && model.startsWith("glm-") -> GLM
                    else -> null
                }
                else -> null
            }
        }

        private val dashScope = setOf("dashscope.aliyuncs.com", "dashscope-intl.aliyuncs.com", "dashscope-us.aliyuncs.com")
    }
}

/** Opt in only for foreground chat requests. Never attach to summaries or title generation. */
internal class ChatSearchScope : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<ChatSearchScope>
}

/** Keep only explicit HTTP(S) citations. Provider-owned search calls never enter the local tool queue. */
internal class WebCitations {
    private val links = linkedSetOf<String>()
    fun read(frame: JSONObject) {
        if (links.size >= 12) return
        fun visit(value: Any?, depth: Int) {
            if (depth > 8 || links.size >= 12) return
            when (value) {
                is JSONObject -> {
                    val link = value.optString("url", "").ifBlank { value.optString("uri", "") }
                    if (link.length in 9..2048 && (link.startsWith("https://") || link.startsWith("http://")) &&
                        link.none { it.isWhitespace() || it == '<' || it == '>' } &&
                        runCatching { URI(link).let { it.host != null && it.userInfo == null } }.getOrDefault(false)) {
                        links.add(link)
                    }
                    for (key in fields) if (value.has(key)) visit(value.opt(key), depth + 1)
                }
                is JSONArray -> for (i in 0 until value.length()) visit(value.opt(i), depth + 1)
            }
        }
        visit(frame, 0)
    }
    fun markdown(): String = if (links.isEmpty()) "" else links.joinToString("\n", prefix = "\n\n") { "- <$it>" }
    private companion object {
        val fields = listOf("annotation", "annotations", "url_citation", "citation", "citations", "response", "output",
            "content", "item", "delta", "choices", "candidates", "groundingMetadata", "groundingChunks", "web", "web_search", "search_info", "search_results")
    }
}
