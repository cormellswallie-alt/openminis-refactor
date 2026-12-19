package com.openminis.app.ui.chat

import com.openminis.app.agent.jobs.AgentCallback
import com.openminis.app.diagnostics.PerfLongCtx

/** Immutable inputs. Never retain a subList, nor chain snapshots across ticks. */
private class JoinedRows(
    private val prefix: List<FlatChatItem>,
    private val tail: List<FlatChatItem>,
) : AbstractList<FlatChatItem>(), RandomAccess {
    override val size = prefix.size + tail.size
    override fun get(index: Int) = if (index < prefix.size) prefix[index] else tail[index - prefix.size]
}

/** Keys are disjoint by construction. Selection and reverse-layout navigation need get and size. */
private class JoinedIndex(
    private val prefix: Map<String, Int>,
    private val tail: Map<String, Int>,
) : AbstractMap<String, Int>() {
    override val size = prefix.size + tail.size
    override fun get(key: String) = tail[key] ?: prefix[key]
    override fun containsKey(key: String) = tail.containsKey(key) || prefix.containsKey(key)
    override val entries: Set<Map.Entry<String, Int>> = object : AbstractSet<Map.Entry<String, Int>>() {
        override val size get() = this@JoinedIndex.size
        override fun iterator() = (prefix.entries.asSequence() + tail.entries.asSequence()).iterator()
    }
}

/** Same merge contract for callers without a pre-indexed tail (including overlapping keys). */
internal fun mergeFlatRowKeyIndex(
    frozenKeyIndex: Map<String, Int>,
    frozenSize: Int,
    liveRows: List<FlatChatItem>,
): Map<String, Int> {
    if (liveRows.isEmpty()) return frozenKeyIndex
    val tail = HashMap<String, Int>(liveRows.size)
    for (i in liveRows.indices) tail[liveRows[i].key] = frozenSize + i
    if (tail.keys.any { it in frozenKeyIndex }) return frozenKeyIndex + tail
    return mergeFlatRowKeyIndex(frozenKeyIndex, tail)
}

// The production builder has already checked collisions and assigned absolute indices.
private fun mergeFlatRowKeyIndex(prefix: Map<String, Int>, tail: Map<String, Int>): Map<String, Int> = when {
    tail.isEmpty() -> prefix
    prefix.isEmpty() -> tail
    else -> JoinedIndex(prefix, tail)
}

/** Left context at a split, including users outside the current assistant continuation. */
internal data class RowHistory(
    val previousUser: Boolean = false,
    val resume: Boolean = false,
    val precedingUser: Boolean = false,
) {
    fun after(m: ChatMessage): RowHistory = RowHistory(
        previousUser = m.role == "user",
        resume = if (m.transparentToResume()) resume else m.role == "assistant",
        precedingUser = precedingUser || (m.role == "user" && m.content.isNotBlank() && m.rendersAsUserBubble()),
    )
}

private fun ChatMessage.transparentToResume() = role == "system" || AgentCallback.isCallbackText(content)

internal class FlatRange(
    val rows: List<FlatChatItem>,
    val index: Map<String, Int>,
    val history: RowHistory,
)

internal class CachedMessageRows(
    val message: ChatMessage,
    val neighbors: RowNeighbors,
    val rows: List<FlatChatItem>,
)

/** Two linear passes within the range. The right boundary must see the live suffix. */
internal fun buildFlatRange(
    messages: List<ChatMessage>,
    from: Int,
    end: Int,
    sessionId: String? = null,
    seedKeys: Set<String> = emptySet(),
    history: RowHistory? = null,
    lastAssistant: Int = messages.indexOfLast { it.role == "assistant" },
    nextAssistant: Boolean = false,
    cache: MutableMap<String, CachedMessageRows>? = null,
    liveFragments: MarkdownFragments? = null,
    previousIndex: Map<String, Int>? = null,
): FlatRange {
    var left = history ?: RowHistory()
    if (history == null) for (i in 0 until from) left = left.after(messages[i])
    var next = nextAssistant
    val followedByResume = BooleanArray(end - from)
    for (i in end - 1 downTo from) {
        followedByResume[i - from] = next
        val m = messages[i]
        if (!m.transparentToResume()) next = m.role == "assistant"
    }
    val rows = ArrayList<FlatChatItem>()
    var index: MutableMap<String, Int>? = if (previousIndex == null) HashMap() else null
    for (i in from until end) {
        if (sessionId != null && i > 0 && i % 100 == 0) {
            PerfLongCtx.step(sessionId, "buildFlatChatItems.progress", "msgIdx=$i of=${messages.size} rowsSoFar=${rows.size}")
        }
        val m = messages[i]
        val neighbors = RowNeighbors(
            left.previousUser, left.resume, left.precedingUser, followedByResume[i - from], i >= lastAssistant,
        )
        val hit = cache?.get(m.id)
        val items = if (hit != null && hit.neighbors == neighbors && hit.message == m) {
            hit.rows
        } else {
            flatMessageRows(m, neighbors, liveFragments, hit?.rows).also {
                cache?.put(m.id, CachedMessageRows(m, neighbors, it))
            }
        }
        // Cache only unsuffixed rows. Pagination or deletion can change collision order.
        for (item in items) {
            // On a warm live tick, validate every emitted key and position. On
            // the first mismatch rebuild just the local map from known rows.
            if (index == null) {
                if (previousIndex?.get(item.key) == seedKeys.size + rows.size) {
                    rows.add(item)
                    continue
                }
                index = HashMap()
                for (j in rows.indices) index[rows[j].key] = seedKeys.size + j
            }
            var candidate = item
            var n = 2
            while (candidate.key in seedKeys || index.containsKey(candidate.key)) {
                candidate = withSuffix(item, n++)
            }
            index[candidate.key] = seedKeys.size + rows.size
            rows.add(candidate)
        }
        left = left.after(m)
    }
    val finalIndex = index ?: if (previousIndex?.size == rows.size) previousIndex else {
        // The tail shrank and every remaining key still matched.
        rows.indices.associate { rows[it].key to seedKeys.size + it }
    }
    return FlatRange(rows, finalIndex, left)
}

internal class ChatRowSnapshot(
    val rows: List<FlatChatItem>,
    val index: Map<String, Int>,
    val frozenCount: Int,
    val frozenReused: Boolean,
)

/** One instance per transcript. A cancelled effect may still be finishing on Default.
 * Serialize writers and publish only immutable results from the active effect. */
internal class ChatRowProjection {
    private var base: List<ChatMessage>? = null
    private val firstPosition = HashMap<String, Int>()
    private val cache = HashMap<String, CachedMessageRows>()
    private var liveFragments: MarkdownFragments? = null
    private var liveIndex: Map<String, Int>? = null
    private var lastAssistant = -1
    private var frozen: FlatRange? = null
    private var frozenNextAssistant = false
    private var frozenEnd = -1

    @Synchronized
    fun render(
        messages: List<ChatMessage>,
        stream: Map<String, StreamingDelta>,
        sessionId: String? = null,
    ): ChatRowSnapshot {
        if (base !== messages) {
            firstPosition.clear()
            for (i in messages.indices.reversed()) firstPosition[messages[i].id] = i
            cache.keys.retainAll(firstPosition.keys)
            lastAssistant = messages.indexOfLast { it.role == "assistant" }
            frozen = null
            base = messages
        }
        var split = messages.size
        for (id in stream.keys) firstPosition[id]?.let { if (it < split) split = it }
        val effective = if (split == messages.size) messages else OverlayMessageListView(messages, stream)
        // Even the first live message can change from/to a callback. The preceding
        // assistant footer depends on the next non-transparent role across this seam.
        var nextAssistant = false
        for (i in split until messages.size) {
            val m = effective[i]
            if (!m.transparentToResume()) {
                nextAssistant = m.role == "assistant"
                break
            }
        }
        val reused = frozen != null && frozenEnd == split && frozenNextAssistant == nextAssistant
        val prefix = if (reused) checkNotNull(frozen) else {
            buildFlatRange(
                messages, 0, split, sessionId, lastAssistant = lastAssistant,
                nextAssistant = nextAssistant, cache = cache,
            ).also {
                frozen = it
                frozenEnd = split
                frozenNextAssistant = nextAssistant
            }
        }
        if (split == messages.size) {
            liveFragments = null
            liveIndex = null
            return ChatRowSnapshot(prefix.rows, prefix.index, prefix.rows.size, reused)
        }
        if (liveFragments == null) liveFragments = MarkdownFragments()
        val live = buildFlatRange(
            effective, split, messages.size, seedKeys = prefix.index.keys,
            history = prefix.history, lastAssistant = lastAssistant, cache = cache,
            liveFragments = liveFragments, previousIndex = if (reused) liveIndex else null,
        )
        liveIndex = live.index
        return ChatRowSnapshot(
            JoinedRows(prefix.rows, live.rows), mergeFlatRowKeyIndex(prefix.index, live.index), prefix.rows.size, reused,
        )
    }
}
