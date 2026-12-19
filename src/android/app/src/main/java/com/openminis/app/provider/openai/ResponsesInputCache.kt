package com.openminis.app.provider.openai

import org.json.JSONArray
import org.json.JSONObject

/** Only the flat, immutable string fields emitted by our Responses builder are reusable. */
internal data class ResponsesItem(
    val kind: String,
    val value: String,
    val callId: String = "",
    val id: String = "",
    val name: String = "",
) {
    companion object {
        fun read(item: JSONObject): ResponsesItem? {
            val type = item.opt("type")
            return when {
                type == null && item.length() == 2 -> {
                    val role = item.opt("role") as? String ?: return null
                    if (role != "user" && role != "assistant") return null
                    ResponsesItem(role, item.opt("content") as? String ?: return null)
                }
                type == "function_call_output" && item.length() == 3 -> ResponsesItem(
                    "function_call_output", item.opt("output") as? String ?: return null,
                    item.opt("call_id") as? String ?: return null,
                )
                type == "function_call" && item.length() == 5 -> ResponsesItem(
                    "function_call", item.opt("arguments") as? String ?: return null,
                    item.opt("call_id") as? String ?: return null,
                    item.opt("id") as? String ?: return null,
                    item.opt("name") as? String ?: return null,
                )
                else -> null
            }
        }
    }
}

/** Never share mutable JSON with a later request. Match the actual post-repair wire values,
 * including re-serialized tool arguments. A changed row need not evict unrelated large results. */
internal class ResponsesInputCache {
    private class Entry(val key: ResponsesItem, val json: String)
    private var entries = emptyMap<Int, Entry>()
    var reusedChars = 0
        private set

    fun clear() {
        entries = emptyMap()
        reusedChars = 0
    }

    fun serialize(body: JSONObject): String {
        reusedChars = 0
        val input = body.optJSONArray("input") ?: return body.toString()
        // A very large single miss would materialize a second huge string. Keep the original
        // streaming JSONObject writer for those requests.
        var inputBudget = 4 * 1024 * 1024
        for (i in 0 until input.length()) {
            val item = input.optJSONObject(i) ?: return body.toString()
            val value = item.opt("output") ?: item.opt("content") ?: item.opt("arguments")
            if (value !is String || value.length > 512 * 1024) return body.toString()
            inputBudget -= value.length
            if (inputBudget < 0) return body.toString()
        }
        // Keep the platform serializer for the envelope, including its key order and escaping.
        // Fail closed on a second (nested) input array or an unexpected serializer format.
        val envelope = try {
            body.put("input", JSONArray()).toString()
        } finally {
            body.put("input", input)
        }
        val marker = "\"input\":[]"
        val at = envelope.indexOf(marker)
        if (at < 0 || at != envelope.lastIndexOf(marker)) return body.toString()
        val end = at + marker.length - 1
        val next = mutableMapOf<Int, Entry>()
        var remaining = 512 * 1024
        val json = buildString {
            append(envelope, 0, end)
            for (i in 0 until input.length()) {
                if (i > 0) append(',')
                val item = input.optJSONObject(i) ?: return body.toString()
                val key = ResponsesItem.read(item) ?: return body.toString()
                val hit = entries[i]?.takeIf { it.key == key }
                val encoded = hit?.json ?: item.toString()
                if (hit != null) reusedChars += encoded.length
                append(encoded)
                if (next.size < 1024 && encoded.length <= remaining) {
                    next[i] = hit ?: Entry(key, encoded)
                    remaining -= encoded.length
                }
            }
            append(envelope, end, envelope.length)
        }
        entries = next
        return json
    }
}
