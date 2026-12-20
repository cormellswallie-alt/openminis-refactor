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
    // Only immutable plain-text messages can participate in a reusable prefix. Avoid retaining
    // messages, mutable tool objects or images beyond the call.
    private var prefix = emptyArray<String>()
    private var sums = IntArray(0)
    private var prefixEncoding = 0
    private var evictions = 0L
    private var prefixEpoch = -1L
    private fun lookup(key: Key) = synchronized(counts) { counts[key] }
    private fun store(key: Key, n: Int, generation: Long) = synchronized(counts) {
        if (generation != epoch) return@synchronized
        storeLocked(key, n)
    }
    private fun storeLocked(key: Key, n: Int) {
        if (counts.put(key, n) == null) weight += key.text.length + 64
        while (weight > 1_048_576 || counts.size > 4096) {
            val first = counts.keys.first()
            weight -= first.text.length + 64
            evictions++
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
        if (history.size <= 2048 && history is java.util.RandomAccess && synchronized(counts) {
                prefixEpoch == evictions && prefixEncoding == enc && prefix.size >= history.size && history.indices.all { i ->
                    val m = history[i]
                    m.contentParts.isEmpty() && m.imageParts.isEmpty() && m.content == prefix[i]
                }
            }) return
        withContext(Dispatchers.Default) {
            var budget = 1_000_000
            val ctx = coroutineContext
            // Copy directly from UTF-16 into one reusable block, keeping message boundaries.
            val pending = ArrayList<Key>(minOf(512, history.size))
            var units = 0
            var buffer: CharArray? = null
            var offsets: IntArray? = null
            fun flush() {
                if (pending.isEmpty()) return
                ctx.ensureActive()
                if (synchronized(counts) { generation != epoch }) { pending.clear(); return }
                val sizes = if (pending.size < 8) null else {
                    val packed = buffer?.takeIf { it.size >= units } ?: CharArray(units).also { buffer = it }
                    val ends = offsets ?: IntArray(512).also { offsets = it }
                    var pos = 0
                    for (i in pending.indices) {
                        val text = pending[i].text
                        text.toCharArray(packed, pos)
                        pos += text.length
                        ends[i] = pos
                    }
                    MinisCore.packedCounts(packed, ends, pending.size, enc)
                }
                if (sizes != null) synchronized(counts) {
                    if (generation == epoch) for (i in pending.indices) {
                        if (sizes[i] >= 0) storeLocked(pending[i], sizes[i])
                    }
                } else for (key in pending) {
                    val n = MinisCore.count(key.text.toByteArray(), enc)
                    if (n >= 0) store(key, n, generation)
                }
                pending.clear()
                units = 0
            }
            fun add(text: String) {
                ctx.ensureActive()
                if (text.isEmpty() || text.length > minOf(262144, budget)) return
                budget -= text.length
                val key = Key(enc, text)
                if (lookup(key) != null) return
                if (text.length > 16384) {
                    val n = MinisCore.count(text.toByteArray(), enc)
                    if (n >= 0) store(key, n, generation)
                } else {
                    if (units + text.length > 49152) flush()
                    if (pending.lastOrNull() != key) {
                        pending.add(key)
                        units += text.length
                    }
                    if (pending.size == 512 || units >= 49152) flush()
                }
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
            flush()
        }
    }
    fun history(history: List<LLMMessage>, model: String?): Int {
        val enc = encoding(model)
        if (enc == 0 || !MinisCore.available) return ContextSizeMeter.estimateTokens(history)
        fun count(s: String) = lookup(Key(enc, s)) ?: ContextSizeMeter.estimateTokens(s)
        var total = 0
        var first = 0
        synchronized(counts) {
            if (prefixEncoding == enc && prefixEpoch == evictions) {
                while (first < minOf(prefix.size, history.size)) {
                    val m = history[first]
                    if (m.contentParts.isNotEmpty() || m.imageParts.isNotEmpty() || m.content != prefix[first]) break
                    first++
                }
                if (first > 0) total = sums[first-1]
            }
            if (first == history.size) return total
            // Keep just one bounded prefix. Reject non-plain messages, and make only one LRU probe per row.
            var units = 0
            for (i in 0 until first) units += prefix[i].length
            val cap = minOf(2048, history.size)
            if (first < cap && history[first].contentParts.isEmpty() && history[first].imageParts.isEmpty()) {
                val next = if (sums.size >= cap) sums else sums.copyOf(cap)
                var n = first
                while (n < cap) {
                    val m = history[n]
                    if (m.contentParts.isNotEmpty() || m.imageParts.isNotEmpty() || units + m.content.length > 262144) break
                    val value = counts[Key(enc, m.content)] ?: break
                    total += ContextSizeMeter.PER_MESSAGE_OVERHEAD + value
                    next[n] = total
                    units += m.content.length
                    n++
                }
                if (n > first) {
                    if (prefix.size == n) {
                        for (i in first until n) prefix[i] = history[i].content
                    } else prefix = Array(n) { history[it].content }
                    sums = next
                    prefixEncoding = enc
                    prefixEpoch = evictions
                    first = n
                }
            }
        }
        for (i in first until history.size) {
            val m = history[i]
            val body = if (m.contentParts.isEmpty()) count(m.content) else m.contentParts.sumOf { p ->
                when (p) {
                    is AgentContentPart.Text -> count(p.text)
                    is AgentContentPart.ToolUse -> count(p.name) + count(p.input.toString()) + ContextSizeMeter.PER_TOOL_PART_OVERHEAD
                    is AgentContentPart.ToolResult -> count(p.name) + count(p.content) + ContextSizeMeter.PER_TOOL_PART_OVERHEAD +
                        (p.imageData?.let { ContextSizeMeter.imageTokens(it) } ?: 0)
                    is AgentContentPart.ImageData -> ContextSizeMeter.imageTokens(p.data)
                }
            }
            total += ContextSizeMeter.PER_MESSAGE_OVERHEAD + body + m.imageParts.sumOf { ContextSizeMeter.imageTokens(it.data) }
        }
        return total
    }
    fun trim() {
        if (!MinisCore.available) return
        synchronized(counts) { counts.clear(); weight = 0; epoch++; prefix = emptyArray(); sums = IntArray(0) }
        if (MinisCore.available) cleaner.launch { MinisCore.count(byteArrayOf(), 0) }
    }
}
