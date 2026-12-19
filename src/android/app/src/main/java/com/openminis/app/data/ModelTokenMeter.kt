package com.openminis.app.data

import com.openminis.app.core.MinisCore
import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.LLMMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/** Only ordinary text is tokenized. Message framing, images and unknown aliases retain estimates. */
internal object ModelTokenMeter {
    private data class Key(val enc: Int, val text: String)
    private val counts = LinkedHashMap<Key, Int>(128, .75f, true)
    private var weight = 0
    private var epoch = 0L
    private val cleaner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private fun lookup(key: Key) = synchronized(counts) { counts[key] }
    private fun store(key: Key, n: Int, generation: Long) = synchronized(counts) {
        if (generation != epoch) return@synchronized
        if (counts.put(key, n) == null) weight += key.text.length + 64
        while (weight > 1_048_576 || counts.size > 4096) {
            val first = counts.keys.first()
            weight -= first.text.length + 64
            counts.remove(first)
        }
    }
    private val modern = Regex("(?:gpt-4o|gpt-4\\.1|gpt-4\\.5|gpt-5(?:\\.[0-9]+)?|o1|o3|o4)(?:-.*)?")
    private val classic = Regex("(?:gpt-4|gpt-3\\.5-turbo)(?:-.*)?")
    internal fun encoding(model: String?): Int {
        val s = model?.lowercase()?.removePrefix("openai/") ?: return 0
        return when {
            modern.matches(s) -> 2
            classic.matches(s) -> 1
            else -> 0
        }
    }
    fun cached(text: String, model: String?): Int? {
        val id = encoding(model)
        if (id == 0 || !MinisCore.available) return null
        return lookup(Key(id, text))
    }
    // New text is measured off the UI thread. Never initialize a vocabulary from a UI lookup.
    suspend fun prepare(history: List<LLMMessage>, model: String?) {
        val generation = synchronized(counts) { epoch }
        val enc = encoding(model)
        if (enc == 0 || !MinisCore.available) return
        withContext(Dispatchers.Default) {
            var budget = 1_000_000
            val ctx = coroutineContext
            fun add(text: String) {
                ctx.ensureActive()
                if (text.isEmpty() || text.length > minOf(262144, budget)) return
                budget -= text.length
                val key = Key(enc, text)
                if (lookup(key) != null) return
                val n = MinisCore.count(text.toByteArray(), enc)
                if (n >= 0) store(key, n, generation)
            }
            for (msg in history.asReversed()) {
                if (msg.contentParts.isEmpty()) add(msg.content)
                for (p in msg.contentParts) when (p) {
                    is AgentContentPart.Text -> add(p.text)
                    is AgentContentPart.ToolUse -> { add(p.name); add(p.input.toString()) }
                    is AgentContentPart.ToolResult -> { add(p.name); add(p.content) }
                    is AgentContentPart.ImageData -> Unit
                }
            }
        }
    }
    fun history(history: List<LLMMessage>, model: String?): Int {
        val enc = encoding(model)
        if (enc == 0 || !MinisCore.available) return ContextSizeMeter.estimateTokens(history)
        fun count(s: String) = lookup(Key(enc, s)) ?: ContextSizeMeter.estimateTokens(s)
        return history.sumOf { m ->
            val body = if (m.contentParts.isEmpty()) count(m.content) else m.contentParts.sumOf { p ->
                when (p) {
                    is AgentContentPart.Text -> count(p.text)
                    is AgentContentPart.ToolUse -> count(p.name) + count(p.input.toString()) + ContextSizeMeter.PER_TOOL_PART_OVERHEAD
                    is AgentContentPart.ToolResult -> count(p.name) + count(p.content) + ContextSizeMeter.PER_TOOL_PART_OVERHEAD +
                        (p.imageData?.let { ContextSizeMeter.imageTokens(it) } ?: 0)
                    is AgentContentPart.ImageData -> ContextSizeMeter.imageTokens(p.data)
                }
            }
            ContextSizeMeter.PER_MESSAGE_OVERHEAD + body + m.imageParts.sumOf { ContextSizeMeter.imageTokens(it.data) }
        }
    }
    fun trim() {
        if (!MinisCore.available) return
        synchronized(counts) { counts.clear(); weight = 0; epoch++ }
        cleaner.launch { MinisCore.count(byteArrayOf(), 0) }
    }
}
