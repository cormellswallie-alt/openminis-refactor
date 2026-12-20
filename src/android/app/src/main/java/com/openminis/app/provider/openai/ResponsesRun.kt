package com.openminis.app.provider.openai

import org.json.JSONArray
import org.json.JSONObject

/** Single-use checkpoints, scoped to one agent run. Never infer storage from an id or cache hit. */
internal class ResponsesRun {
    private class Checkpoint(val id: String, val prefix: List<ResponsesItem>, val instructions: String?)
    private var checkpoint: Checkpoint? = null
    private var generation = 0L
    private var owner: OpenAIProvider? = null
    private var model: String? = null
    private var session: String? = null
    private val cache = ResponsesInputCache()
    private val tools = ResponsesToolCache()

    @Synchronized fun clear() {
        generation++
        owner = null
        model = null
        session = null
        tools.clear()
        checkpoint = null
        cache.clear()
    }

    @Synchronized fun toolsFor(provider: OpenAIProvider): ResponsesToolCache {
        if (owner != null && (owner !== provider || model != provider.model.id || session != provider.sessionId)) clear()
        owner = provider
        model = provider.model.id
        session = provider.sessionId
        return tools
    }

    @Synchronized fun prepare(provider: OpenAIProvider, full: JSONObject, allowStored: Boolean): Attempt {
        toolsFor(provider)
        val previous = checkpoint
        checkpoint = null
        val ticket = ++generation
        val input = full.getJSONArray("input")
        val current = if (allowStored && !session.isNullOrBlank() && full.opt("store") == true &&
            full.opt("stream") == true && full.opt("model") == model && !full.has("previous_response_id") &&
            !full.has("conversation") && !full.has("prompt") && !full.has("truncation") &&
            !full.has("background") && localToolsOnly(full)) snapshot(input) else null
        val instructions = full.opt("instructions") as? String
        var wire = full
        if (current != null && previous != null && instructions == previous.instructions) {
            val n = previous.prefix.size
            if (current.size > n && current.subList(0, n) == previous.prefix &&
                current.subList(n, current.size).all { it.kind == "user" || it.kind == "function_call_output" }) {
                val tail = JSONArray()
                for (i in n until input.length()) tail.put(input.get(i))
                wire = JSONObject()
                for (key in full.keys()) wire.put(key, full.get(key))
                wire.put("input", tail).put("previous_response_id", previous.id)
            }
        }
        return Attempt(ticket, full, wire, current, instructions)
    }

    private fun localToolsOnly(body: JSONObject): Boolean {
        val tools = body.optJSONArray("tools") ?: return !body.has("tools")
        return (0 until tools.length()).all { tools.optJSONObject(it)?.opt("type") == "function" }
    }

    private fun snapshot(input: JSONArray): List<ResponsesItem>? {
        if (input.length() !in 1..4096) return null
        val rows = ArrayList<ResponsesItem>(input.length())
        val ids = mutableSetOf<String>()
        val pending = mutableSetOf<String>()
        var budget = 2 * 1024 * 1024
        for (i in 0 until input.length()) {
            val item = ResponsesItem.read(input.optJSONObject(i) ?: return null) ?: return null
            budget -= item.value.length
            if (budget < 0) return null
            when (item.kind) {
                "function_call" -> if (!ids.add(item.callId) || !pending.add(item.callId)) return null
                "function_call_output" -> if (!pending.remove(item.callId) ||
                    item.value == ResponsesToolPairing.PLACEHOLDER_OUTPUT) return null
                else -> if (pending.isNotEmpty()) return null
            }
            rows.add(item)
        }
        return rows.takeIf { pending.isEmpty() }
    }

    inner class Attempt(
        private val ticket: Long,
        val full: JSONObject,
        val wire: JSONObject,
        private val current: List<ResponsesItem>?,
        private val instructions: String?,
    ) {
        private var completed: JSONObject? = null
        private var invalid = false
        private var canRetry = wire !== full
        private var retried = false

        fun serialize(body: JSONObject): String = synchronized(this@ResponsesRun) {
            if (ticket == generation && body === full) cache.serialize(body) else body.toString()
        }

        fun reject(status: Int, error: JSONObject?): Boolean {
            if (!canRetry || (status != 400 && status != 404) || error == null) return false
            val code = error.opt("code") as? String
            val missing = code == "previous_response_not_found" || code == "previous_response_id_not_found"
            val rejectedParameter = error.opt("param") == "previous_response_id" &&
                (code == "invalid_value" || code == "invalid_request_error" || code == "not_found" ||
                    (code == null && error.opt("type") == "invalid_request_error"))
            if (!missing && !rejectedParameter) return false
            canRetry = false
            retried = true
            return true
        }

        fun malformed() {
            invalid = true
            canRetry = false
        }

        // Called BEFORE dispatch. Never replay after an output, tool start, or unknown event.
        fun observeDelta() {
            if (current == null) return
            canRetry = false
            if (completed != null) invalid = true
        }

        fun observe(event: JSONObject): Boolean {
            if (current == null) return false
            when (event.optString("type")) {
                "response.created", "response.in_progress" -> Unit
                "error" -> return reject(400, event.optJSONObject("error") ?: event)
                "response.failed" -> return reject(400, event.optJSONObject("response")?.optJSONObject("error"))
                "response.completed" -> {
                    canRetry = false
                    if (completed != null) invalid = true
                    completed = event.optJSONObject("response")
                }
                else -> {
                    canRetry = false
                    if (completed != null) invalid = true
                }
            }
            return false
        }

        fun commit() {
            val response = completed ?: return
            val rows = current ?: return
            if (invalid || retried || response.opt("store") != true || response.opt("status") != "completed" ||
                !response.isNull("error") || !response.isNull("incomplete_details")) return
            val parent = wire.opt("previous_response_id") as? String
            if (parent != null && response.opt("previous_response_id") != parent) return
            if (parent == null && !response.isNull("previous_response_id")) return
            val id = response.opt("id") as? String ?: return
            if (id == parent) return
            if (!id.matches(Regex("resp_[a-zA-Z0-9_-]{1,192}"))) return
            val output = project(response.optJSONArray("output") ?: return) ?: return
            synchronized(this@ResponsesRun) {
                if (generation == ticket) checkpoint = Checkpoint(id, rows + output, instructions)
            }
        }
    }

    // Match the history the Agent actually reconstructs, including normalized JSON arguments.
    private fun project(output: JSONArray): List<ResponsesItem>? {
        val items = mutableListOf<ResponsesItem>()
        for (i in 0 until output.length()) {
            val item = output.optJSONObject(i) ?: return null
            if (!item.isNull("status") && item.opt("status") != "completed") return null
            when (item.opt("type")) {
                "reasoning" -> continue
                "message" -> {
                    if (items.isNotEmpty() || item.opt("role") != "assistant") return null
                    val parts = item.optJSONArray("content") ?: return null
                    val text = StringBuilder()
                    for (j in 0 until parts.length()) {
                        val part = parts.optJSONObject(j) ?: return null
                        if (part.opt("type") != "output_text") return null
                        text.append(part.opt("text") as? String ?: return null)
                    }
                    if (text.isBlank()) return null
                    items.add(ResponsesItem("assistant", text.toString()))
                }
                "function_call" -> {
                    val call = item.opt("call_id") as? String ?: return null
                    val id = item.opt("id") as? String ?: return null
                    val name = item.opt("name") as? String ?: return null
                    if (call.isBlank() || id.isBlank() || name.isBlank() || call.length > 64 || id.length > 64) return null
                    val args = item.opt("arguments") as? String ?: return null
                    val normalized = try { JSONObject(args).toString() } catch (_: org.json.JSONException) { return null }
                    items.add(ResponsesItem("function_call", normalized, call, id, name))
                }
                else -> return null
            }
        }
        return items.takeIf { it.isNotEmpty() }
    }
}
