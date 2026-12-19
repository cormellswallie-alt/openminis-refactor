package com.openminis.app.ui.chat

/** Built once per canonical window. Streaming updates usually address just one id.
 * Preserve transcript order even if the map is out of order, or ids repeat. */
internal class ChatRenderWindow(val messages: List<ChatMessage>) {
    val compacted = HashMap<String, Boolean>()
    private val positions = HashMap<String, Int>()
    private var duplicates = false
    private val toolOffsets = IntArray(messages.size + 1)
    private val persisted = ArrayList<AssistantBlock>()
    private var lastAssistant = -1

    init {
        for ((i, message) in messages.withIndex()) {
            if (positions.put(message.id, i) != null) duplicates = true
            compacted[message.id] = message.isCompactedHistory
            if (message.role == "assistant") {
                lastAssistant = i
                message.toolBlocks.filterTo(persisted, ::isFloatingToolBlock)
            }
            toolOffsets[i + 1] = persisted.size
        }
    }

    fun followTarget(stream: Map<String, StreamingDelta>): Pair<Int, ChatMessage>? {
        if (lastAssistant < 0) return null
        if (stream.isEmpty()) return messages.lastIndex to messages[lastAssistant]
        var count = 0
        var last = -1
        fun visit(i: Int) {
            count++
            if (i > last && messages[i].role == "assistant") last = i
        }
        if (duplicates) {
            for (i in messages.indices) if (messages[i].id in stream) visit(i)
        } else {
            for (id in stream.keys) positions[id]?.let { visit(it) }
        }
        return (count - 1) to if (last < 0) messages[lastAssistant] else OverlayMessageListView(messages, stream)[last]
    }

    fun hasTools(stream: Map<String, StreamingDelta>): Boolean {
        if (stream.values.any { it.toolBlocks.any(::isFloatingToolBlock) }) return true
        if (persisted.isEmpty()) return false
        if (duplicates) return messages.indices.any { i ->
            toolOffsets[i + 1] > toolOffsets[i] && messages[i].id !in stream
        }
        var remaining = persisted.size
        for (id in stream.keys) {
            val i = positions[id] ?: continue
            remaining -= toolOffsets[i + 1] - toolOffsets[i]
        }
        return remaining > 0
    }

    /** A text-only tick with unchanged tools must not rebuild the historical list. */
    fun toolChanges(stream: Map<String, StreamingDelta>): Map<Int, List<AssistantBlock>> {
        if (stream.isEmpty()) return emptyMap()
        if (!duplicates && stream.size == 1) {
            val (id, delta) = stream.entries.first()
            val i = positions[id] ?: return emptyMap()
            val tools = replacement(i, delta) ?: return emptyMap()
            return mapOf(i to tools)
        }
        val changes = sortedMapOf<Int, List<AssistantBlock>>()
        fun visit(i: Int, delta: StreamingDelta) {
            replacement(i, delta)?.let { changes[i] = it }
        }
        if (duplicates) {
            for (i in messages.indices) stream[messages[i].id]?.let { visit(i, it) }
        } else {
            for ((id, delta) in stream) positions[id]?.let { visit(it, delta) }
        }
        return changes
    }

    private fun replacement(i: Int, delta: StreamingDelta): List<AssistantBlock>? {
        if (messages[i].role != "assistant") return null
        val start = toolOffsets[i]
        val end = toolOffsets[i + 1]
        if (start == end && delta.toolBlocks.none(::isFloatingToolBlock)) return null
        val tools = delta.toolBlocks.filter(::isFloatingToolBlock)
        if (tools.size == end - start && tools.indices.all { tools[it] == persisted[start + it] }) return null
        return tools
    }

    fun tools(changes: Map<Int, List<AssistantBlock>>): List<AssistantBlock> {
        if (changes.isEmpty()) return persisted
        if (changes.size == 1) {
            val (i, tools) = changes.entries.first()
            return ReplacedTools(persisted, toolOffsets[i], toolOffsets[i + 1], tools)
        }
        return buildList {
            var at = 0
            for ((i, blocks) in changes) {
                while (at < toolOffsets[i]) add(persisted[at++])
                addAll(blocks)
                at = toolOffsets[i + 1]
            }
            while (at < persisted.size) add(persisted[at++])
        }
    }
}

/** One tool range replaced without copying every prior result on a status tick. */
private class ReplacedTools(
    private val base: List<AssistantBlock>,
    private val start: Int,
    end: Int,
    private val tools: List<AssistantBlock>,
) : AbstractList<AssistantBlock>(), RandomAccess {
    private val shift = end - start - tools.size
    override val size = base.size - shift
    override fun get(index: Int): AssistantBlock = when {
        index < start -> base[index]
        index < start + tools.size -> tools[index - start]
        else -> base[index + shift]
    }
}

private fun isFloatingToolBlock(tb: AssistantBlock): Boolean =
    tb.toolStatus != null && tb.kind != "thinking" && tb.kind != "info"

/** Mirrors flatMessageRows' tool branch, including legacy kinds and tools without status. */
internal fun transcriptDetailTools(
    messages: List<ChatMessage>,
    stream: Map<String, StreamingDelta>,
): List<AssistantBlock> = buildList {
    for (message in messages) {
        if (message.role == "user") continue
        val blocks = stream[message.id]?.toolBlocks ?: message.toolBlocks
        blocks.filterTo(this) { it.kind != "text" && it.kind != "thinking" && it.kind != "info" }
    }
}

/** Keep a manual tool page on the same call when older pages are prepended.
 * Check the common unchanged position first, including duplicate legacy ids. */
internal data class ToolPage(val id: String, val index: Int) {
    fun resolve(blocks: List<AssistantBlock>): Int =
        if (blocks.getOrNull(index)?.id == id) index else blocks.indexOfFirst { it.id == id }
}

internal fun List<AssistantBlock>.pageAt(index: Int): ToolPage? = getOrNull(index)?.let { ToolPage(it.id, index) }
