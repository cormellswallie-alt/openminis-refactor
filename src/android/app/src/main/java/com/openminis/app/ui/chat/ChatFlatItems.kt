package com.openminis.app.ui.chat

internal sealed class FlatChatItem {
    abstract val key: String
    abstract val contentType: String

    /**
     * [T-android-candidate-bubble-gap] `precededByUser` is true when the
     * immediately-preceding flat item is also a user bubble (e.g. two
     * candidate / queued messages sent back to back). Consecutive user
     * bubbles have no intervening AssistantHeader row to create visual
     * separation, and the LazyColumn's `spacedBy(2.dp)` alone is too tight
     * — the two bubbles read as one. When set, UserMessageBubble adds extra
     * top padding so the pair is clearly two distinct messages.
     */
    class UserBubble(
        val message: ChatMessage,
        val precededByUser: Boolean = false,
    ) : FlatChatItem() {
        override val key = "user:${message.id}"
        override val contentType = "user"
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is UserBubble) return false
            // ChatMessage is a data class; reuse its equals (cheap for user
            // bubbles which carry short content and small attachment lists).
            return message == other.message && precededByUser == other.precededByUser
        }
        override fun hashCode(): Int = message.hashCode() * 31 + precededByUser.hashCode()
    }

    data class AssistantHeader(
        val messageId: String,
        val modelId: String? = null,
        val modelDisplayName: String? = null,
        val providerType: String? = null,
    ) : FlatChatItem() {
        override val key = "header:$messageId"
        override val contentType = "header"
    }

    /**
     * [T-android-scheduled-task-card] A fired scheduled task. Carries the
     * parsed marker so the card can show the next fire time and offer to
     * cancel, neither of which the raw message text can express.
     */
    class ScheduledTaskCardItem(
        val message: ChatMessage,
        val marker: com.openminis.app.scheduled.ScheduledTaskMarker,
    ) : FlatChatItem() {
        override val key = "scheduled:${message.id}"
        override val contentType = "scheduled"
        override fun equals(other: Any?): Boolean =
            this === other || (other is ScheduledTaskCardItem && message == other.message)
        override fun hashCode(): Int = message.hashCode()
    }

    class AgentCallbackCard(
        val message: ChatMessage,
        val callback: com.openminis.app.agent.jobs.AgentCallback,
    ) : FlatChatItem() {
        override val key = "callback:${message.id}"
        override val contentType = "callback"
        override fun equals(other: Any?): Boolean =
            this === other || (other is AgentCallbackCard && message == other.message)
        override fun hashCode(): Int = message.hashCode()
    }

    // Long bodies use identity, not a length proxy. A correction can replace
    // text without changing its length, including the parent copy payload.
    class AssistantText(
        val messageId: String,
        val block: AssistantBlock,
        val isStreaming: Boolean,
        /** Joined raw markdown of the parent message, used by the selection toolbar's Copy Markdown action. */
        val messageMarkdown: String,
    ) : FlatChatItem() {
        override val key = "text:$messageId:${block.id}"
        override val contentType = "text"
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is AssistantText) return false
            return messageId == other.messageId &&
                block === other.block &&
                isStreaming == other.isStreaming &&
                messageMarkdown === other.messageMarkdown
        }
        override fun hashCode(): Int {
            var h = messageId.hashCode()
            h = h * 31 + System.identityHashCode(block)
            h = h * 31 + isStreaming.hashCode()
            h = h * 31 + System.identityHashCode(messageMarkdown)
            return h
        }
    }

    /**
     * One rendered markdown sub-block (paragraph, code block, list, …) of an
     * AssistantText. Pattern A from the streaming-markdown research: each
     * block is its own LazyColumn item so completed blocks are frozen by
     * LazyList's per-item anchor and only the trailing "live" block
     * re-parses on every chunk. Replaces the previous "whole AssistantText
     * is a single LazyColumn item containing an internal Column of blocks"
     * design which caused the user's scroll position to drift mid-stream.
     */
    class AssistantMarkdownBlock(
        val messageId: String,
        val parentBlockId: String,
        val rawText: String,
        val blockIndex: Int,
        val isLastBlockOfMessage: Boolean,
        val messageIsStreaming: Boolean,
        /** Joined raw markdown of the parent message, used by Copy Markdown. */
        val messageMarkdown: String,
        previous: AssistantMarkdownBlock? = null,
    ) : FlatChatItem() {
        // Parent copy text changes every tick, but stable fragment keys need
        // neither a String allocation nor a new hash. Do not retain old rows.
        override val key: String = if (previous != null && previous.blockIndex == blockIndex &&
            previous.parentBlockId == parentBlockId && previous.messageId == messageId
        ) previous.key else "mdblock:$messageId:$parentBlockId:$blockIndex"
        override val contentType = "mdblock"
        /** True when this fragment is the streaming tail of a live message. */
        val isStreaming: Boolean get() = messageIsStreaming && isLastBlockOfMessage
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is AssistantMarkdownBlock) return false
            return messageId == other.messageId &&
                parentBlockId == other.parentBlockId &&
                blockIndex == other.blockIndex &&
                isLastBlockOfMessage == other.isLastBlockOfMessage &&
                messageIsStreaming == other.messageIsStreaming &&
                rawText === other.rawText &&
                messageMarkdown === other.messageMarkdown
        }
        override fun hashCode(): Int {
            var h = messageId.hashCode()
            h = h * 31 + parentBlockId.hashCode()
            h = h * 31 + blockIndex
            h = h * 31 + isLastBlockOfMessage.hashCode()
            h = h * 31 + messageIsStreaming.hashCode()
            h = h * 31 + System.identityHashCode(rawText)
            h = h * 31 + System.identityHashCode(messageMarkdown)
            return h
        }
    }

    data class AssistantThinking(
        val messageId: String,
        val block: AssistantBlock,
        val isLast: Boolean,
        val messageIsStreaming: Boolean,
        // T300: thinking level captured at the message's creation. Null
        // for assistant messages restored from DB (legacy / pre-T300) —
        // the renderer falls back to the chat's current level.
        val messageThinkingLevel: com.openminis.app.data.model.ThinkingLevel? = null,
        // [T-android-thinking-auto-collapse] True when this thinking block
        // is the LAST block of any kind in the message (including text /
        // tool_use), not merely the last thinking block. Drives the
        // auto-collapse `isStreaming` signal so a thinking block flips to
        // collapsed the moment a subsequent text or tool block arrives —
        // mirrors iOS ThinkingBlockView, which only sees `isStreaming=true`
        // while it really is the trailing block. Defaults false so DB-
        // restored / legacy items render collapsed (the pre-change
        // behaviour for non-trailing thinking).
        val isLastBlockOverall: Boolean = false,
    ) : FlatChatItem() {
        override val key = "thinking:$messageId:${block.id}"
        override val contentType = "thinking"
    }

    data class AssistantToolUse(
        val messageId: String,
        val block: AssistantBlock,
        val allToolBlocks: List<AssistantBlock>,
        /** True if this is the last cancelled tool in its message — only one Retry button per message. */
        val isLastCancelled: Boolean = false,
    ) : FlatChatItem() {
        override val key = "tool:$messageId:${block.id}"
        override val contentType = "tool"
    }

    data class AssistantInfo(
        val messageId: String,
        val block: AssistantBlock,
    ) : FlatChatItem() {
        override val key = "info:$messageId:${block.id}"
        override val contentType = "info"
    }

    data class AssistantTyping(val messageId: String) : FlatChatItem() {
        override val key = "typing:$messageId"
        override val contentType = "typing"
    }

    data class AssistantError(val messageId: String, val error: String) : FlatChatItem() {
        override val key = "error:$messageId"
        override val contentType = "error"
    }

    /**
     * [T-android-usage-capsule-time] Token usage + finish time for a completed
     * assistant turn. Emitted last so the flat path ends a turn exactly the way
     * AssistantMessageView does, keeping the two renderers in step.
     */
    data class AssistantUsage(
        val messageId: String,
        val usage: ChatTokenUsage,
        val completedAt: Long?,
    ) : FlatChatItem() {
        override val key = "usage:$messageId"
        override val contentType = "usage"
    }

    /**
     * Action bar + compact speed/context stats rendered beneath a completed
     * assistant turn (Copy, Regenerate, Read Aloud, Share, More + tok/s & ctx).
     */
    class AssistantFooter(
        val messageId: String,
        val copyText: String,
        val tokenUsage: ChatTokenUsage? = null,
        val completedAt: Long? = null,
        val hasPrecedingUser: Boolean = true,
    ) : FlatChatItem() {
        override val key = "footer:$messageId"
        override val contentType = "footer"
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is AssistantFooter) return false
            return messageId == other.messageId &&
                copyText === other.copyText &&
                tokenUsage == other.tokenUsage &&
                completedAt == other.completedAt &&
                hasPrecedingUser == other.hasPrecedingUser
        }
        override fun hashCode(): Int {
            var h = messageId.hashCode()
            h = h * 31 + System.identityHashCode(copyText)
            h = h * 31 + (tokenUsage?.hashCode() ?: 0)
            h = h * 31 + (completedAt?.hashCode() ?: 0)
            h = h * 31 + hasPrecedingUser.hashCode()
            return h
        }
    }

    /**
     * See [AssistantText] — same cheap-equals rationale.
     */
    class AssistantLegacyContent(
        val messageId: String,
        val content: String,
        val isStreaming: Boolean,
        /** Same as content here (no separate text-block markdown for legacy rows). */
        val messageMarkdown: String = content,
    ) : FlatChatItem() {
        override val key = "legacy:$messageId"
        override val contentType = "legacy"
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is AssistantLegacyContent) return false
            return messageId == other.messageId &&
                isStreaming == other.isStreaming &&
                content === other.content &&
                messageMarkdown === other.messageMarkdown
        }
        override fun hashCode(): Int {
            var h = messageId.hashCode()
            h = h * 31 + isStreaming.hashCode()
            h = h * 31 + System.identityHashCode(content)
            h = h * 31 + System.identityHashCode(messageMarkdown)
            return h
        }
    }
}

/**
 * T-streaming-side-channel: overlay any active [StreamingDelta]s on top of
 * the canonical [messages] list, producing the snapshot
 * [buildFlatChatItems] should fold over. The original [messages] list is
 * never mutated; affected entries are replaced via `copy()` so downstream
 * keying / equality stays correct. When [streaming] is empty the input is
 * returned as-is to skip the per-element walk on idle frames.
 */
internal fun mergeStreamingOverlay(
    messages: List<ChatMessage>,
    streaming: Map<String, StreamingDelta>,
): List<ChatMessage> {
    if (streaming.isEmpty()) return messages
    return messages.map { m ->
        val delta = streaming[m.id] ?: return@map m
        m.copy(
            content = delta.content,
            isStreaming = true,
            toolBlocks = delta.toolBlocks,
            isAwaitingModelResponse = delta.isAwaitingModelResponse,
        )
    }
}

/**
 * [T-android-stream-overlay-subset] The streaming-overlaid messages ONLY —
 * every message whose id is in [streaming], with the live delta applied, in
 * their original order. Nothing else is copied.
 *
 * The render window uses its own indexed lookup. This ordered subset also
 * serves as a reference for testing the indexed follow target.
 */
internal fun streamingOverlaySubset(
    messages: List<ChatMessage>,
    streaming: Map<String, StreamingDelta>,
): List<ChatMessage> {
    if (streaming.isEmpty()) return emptyList()
    val out = ArrayList<ChatMessage>(streaming.size)
    for (m in messages) {
        val delta = streaming[m.id] ?: continue
        out.add(
            m.copy(
                content = delta.content,
                isStreaming = true,
                toolBlocks = delta.toolBlocks,
                isAwaitingModelResponse = delta.isAwaitingModelResponse,
            )
        )
    }
    return out
}

/**
 * Zero-copy random-access view overlaying [streaming] deltas on top of [base] without
 * cloning the untouched message prefix on every 80ms streaming tick.
 */
internal class OverlayMessageListView(
    private val base: List<ChatMessage>,
    private val streaming: Map<String, StreamingDelta>,
) : AbstractList<ChatMessage>() {
    override val size: Int get() = base.size

    override fun get(index: Int): ChatMessage {
        val m = base[index]
        val delta = streaming[m.id] ?: return m
        return m.copy(
            content = delta.content,
            isStreaming = true,
            toolBlocks = delta.toolBlocks,
            isAwaitingModelResponse = delta.isAwaitingModelResponse,
        )
    }
}

/**
 * Collect floating tool blocks across persisted [messages] overlaid with [streaming]
 * without allocating a copied message list or intermediate filter/flatMap lists.
 */
internal fun collectLiveFloatingToolBlocks(
    messages: List<ChatMessage>,
    streaming: Map<String, StreamingDelta>,
): List<AssistantBlock> {
    val out = ArrayList<AssistantBlock>()
    for (m in messages) {
        if (m.role != "assistant") continue
        val blocks = streaming[m.id]?.toolBlocks ?: m.toolBlocks
        for (tb in blocks) {
            if (tb.toolStatus != null && tb.kind != "thinking" && tb.kind != "info") {
                out.add(tb)
            }
        }
    }
    return out
}

/**
 * [T-android-fab-up-target] True when this message renders as a real user
 * bubble — something the user actually typed and can navigate back to.
 *
 * `role == "user"` is NOT that test. Two kinds of system-written message also
 * carry the user role and are rendered as their own cards instead of a bubble:
 * a scheduled task's prompt ([ScheduledTaskCardItem]) and a sub agent callback
 * ([AgentCallbackCard]). Anything walking "the user's turns" has to agree with
 * what [buildFlatChatItems] actually emitted, or it will aim at a turn that has
 * no `user:` row to land on.
 *
 * Kept beside the branch it mirrors so the two cannot drift apart.
 */
internal fun ChatMessage.rendersAsUserBubble(): Boolean {
    if (role != "user") return false
    if (com.openminis.app.scheduled.ScheduledTaskMarker.parse(content) != null) return false
    if (com.openminis.app.agent.jobs.AgentCallback.isCallbackText(content)) return false
    return true
}

internal fun buildFlatChatItems(
    messages: List<ChatMessage>,
    sessionId: String? = null,
    fromIndex: Int = 0,
    seedKeys: Set<String> = emptySet(),
): List<FlatChatItem> = buildFlatRange(
    messages, fromIndex, messages.size, sessionId, seedKeys,
).rows

// Only these facts outside a message affect the rows it emits. In particular
// the last assistant keeps fine-grained markdown even across trailing users.
internal data class RowNeighbors(
    val previousUser: Boolean,
    val resume: Boolean,
    val precedingUser: Boolean,
    val followedByResume: Boolean,
    val lastAssistant: Boolean,
)

internal fun flatMessageRows(
    message: ChatMessage,
    neighbors: RowNeighbors,
    liveFragments: MarkdownFragments? = null,
    previous: List<FlatChatItem>? = null,
): List<FlatChatItem> {
    val out = ArrayList<FlatChatItem>(4)
    if (message.role == "user") {
        // [T-android-scheduled-task-card] A task's own prompt, not the
        // user's typing. Checked before the callback branch: the two
        // markers are disjoint, and this keeps the plain-bubble fallthrough
        // in one place.
        val sched = com.openminis.app.scheduled.ScheduledTaskMarker.parse(message.content)
        if (sched != null) {
            out.add(FlatChatItem.ScheduledTaskCardItem(message, sched))
            return out
        }
        // [T-p2-agent-callback] [T-android-subagent-callback-visible] A system-written agent callback
        // renders as its own card — every one of them, progress and final alike.
        val callback = if (com.openminis.app.agent.jobs.AgentCallback.isCallbackText(message.content))
            com.openminis.app.agent.jobs.AgentCallback.parse(message.content) else null
        if (callback != null) {
            out.add(FlatChatItem.AgentCallbackCard(message, callback))
            return out
        }
        // [T-android-candidate-bubble-gap] Flag when the previous message
        // is also a user message so the bubble can add a separating top
        // gap — back-to-back candidate / queued sends otherwise have no
        // AssistantHeader between them and visually merge.
        val prevIsUser = neighbors.previousUser
        out.add(FlatChatItem.UserBubble(message, precededByUser = prevIsUser))
        return out
    }
    // System messages (slash-command notices, compact divider, etc.) render
    // as horizontal-divider rows — no "Minis" attribution, no card. Skip
    // the assistant header so each info block stands on its own. Mirrors
    // iOS systemDividerRow / compactDividerRow.
    val isSystem = message.role == "system"
    val joinedMarkdown = message.joinedMarkdown()
    if (!isSystem && !neighbors.resume) {
        out.add(
            FlatChatItem.AssistantHeader(
                messageId = message.id,
                modelId = message.modelId,
                modelDisplayName = message.modelDisplayName,
                providerType = message.providerType,
            ),
        )
    }

    val blocks = message.toolBlocks
    val toolPillBlocks = blocks.filter { it.kind == "tool_use" }
    val lastThinkingId = blocks.lastOrNull { it.kind == "thinking" }?.id
    // [T-android-thinking-auto-collapse] Id of the last block of ANY
    // kind — used to flip the trailing thinking block's auto-collapse
    // signal the moment a subsequent text / tool_use arrives. See
    // AssistantThinking.isLastBlockOverall KDoc.
    val lastBlockId = blocks.lastOrNull()?.id
    val lastTextIdx = blocks.indexOfLast { it.kind == "text" }
    val hasAnyTextBlock = lastTextIdx >= 0
    // Only the last cancelled tool_use in the message gets the Retry button —
    // retryLast() re-runs the whole turn, so one button is enough.
    val lastCancelledToolId = blocks.lastOrNull { it.kind == "tool_use" && it.toolStatus == ToolBlockStatus.CANCELLED }?.id

    blocks.forEachIndexed { index, block ->
        when (block.kind) {
            "text" -> {
                if (block.content.isNotEmpty()) {
                    val isLastText = index == lastTextIdx
                    // [T-android-defensive-fragment-merge] [T-android-largecontent-guard-position] Pattern A: split
                    // this text block's content into independent markdown fragments so each becomes its own LazyColumn
                    // item.
                    val blockIsStreaming = message.isStreaming && isLastText
                    if (!blockIsStreaming &&
                        block.content.length > LARGE_MESSAGE_THRESHOLD_CHARS
                    ) {
                        out.add(FlatChatItem.AssistantMarkdownBlock(
                            messageId = message.id,
                            parentBlockId = block.id,
                            rawText = block.content,
                            blockIndex = 0,
                            isLastBlockOfMessage = isLastText,
                            messageIsStreaming = false,
                            messageMarkdown = joinedMarkdown,
                        ))
                        return@forEachIndexed
                    }
                    val rawFragments = if (blockIsStreaming && liveFragments != null) {
                        liveFragments.split(block.content)
                    } else {
                        splitMarkdownIntoBlockTexts(block.content)
                    }
                    // [T-android-stream-end-reflow-flicker-v18] [T-android-flatitems-sublist-cme] Preserve
                    // per-fragment FlatChatItem keys across the streaming→idle boundary.
                    val fragments = if (isLastText && neighbors.lastAssistant) {
                        rawFragments
                    } else {
                        coalesceMarkdownFragments(rawFragments)
                    }
                    if (fragments.isEmpty()) {
                        // Defensive: if the splitter returns nothing for
                        // a non-empty input (shouldn't happen), fall back
                        // to a single fragment so content isn't dropped.
                        out.add(FlatChatItem.AssistantMarkdownBlock(
                            messageId = message.id,
                            parentBlockId = block.id,
                            rawText = block.content,
                            blockIndex = 0,
                            isLastBlockOfMessage = isLastText && message.isStreaming,
                            messageIsStreaming = message.isStreaming && isLastText,
                            messageMarkdown = joinedMarkdown,
                        ))
                    } else {
                        fragments.forEachIndexed { fragIdx, raw ->
                            val isLastFragOfText = fragIdx == fragments.lastIndex
                            out.add(FlatChatItem.AssistantMarkdownBlock(
                                messageId = message.id,
                                parentBlockId = block.id,
                                rawText = raw,
                                blockIndex = fragIdx,
                                previous = previous?.getOrNull(out.size) as? FlatChatItem.AssistantMarkdownBlock,
                                isLastBlockOfMessage = isLastText && isLastFragOfText,
                                messageIsStreaming = message.isStreaming && isLastText,
                                messageMarkdown = joinedMarkdown,
                            ))
                        }
                    }
                }
            }
            "thinking" -> out.add(FlatChatItem.AssistantThinking(
                messageId = message.id,
                block = block,
                isLast = block.id == lastThinkingId,
                messageIsStreaming = message.isStreaming,
                messageThinkingLevel = message.thinkingLevel,
                isLastBlockOverall = block.id == lastBlockId,
            ))
            "info" -> out.add(FlatChatItem.AssistantInfo(
                messageId = message.id,
                block = block,
            ))
            else -> out.add(FlatChatItem.AssistantToolUse(
                messageId = message.id,
                block = block,
                allToolBlocks = toolPillBlocks,
                isLastCancelled = block.id == lastCancelledToolId,
            ))
        }
    }

    // [T-android-typing-hidden-thinking] T300 Typing indicator: show while streaming and either (a) no
    // visible content has arrived yet, or (b) we're in the network gap waiting on the model's next
    // response.
    val hasVisibleContent = message.content.isNotEmpty() || blocks.any {
        when (it.kind) {
            "info" -> false
            "thinking" -> message.thinkingLevel?.isEnabled ?: true
            "text" -> it.content.isNotEmpty()
            else -> true // tool_use pills render immediately
        }
    }
    if (message.isStreaming && (!hasVisibleContent || message.isAwaitingModelResponse)) {
        out.add(FlatChatItem.AssistantTyping(message.id))
    }

    // Legacy fallback: pre-migration sessions stored all text in message.content
    // with no text-kind blocks. Render it after blocks in that case only.
    if (!hasAnyTextBlock && message.content.isNotEmpty()) {
        out.add(FlatChatItem.AssistantLegacyContent(
            messageId = message.id,
            content = message.content,
            isStreaming = message.isStreaming,
        ))
    }

    // Inline error banner
    message.error?.let {
        out.add(FlatChatItem.AssistantError(message.id, it))
    }

    // Action footer closes every completed non-system assistant turn that has
    // visible output (unless a resume-continuation assistant turn follows right after).
    if (!isSystem && !message.isStreaming && !neighbors.followedByResume &&
        (joinedMarkdown.isNotBlank() || hasVisibleContent)
    ) {
        out.add(
            FlatChatItem.AssistantFooter(
                messageId = message.id,
                copyText = joinedMarkdown,
                tokenUsage = message.tokenUsage,
                completedAt = message.completedAt,
                hasPrecedingUser = neighbors.precedingUser,
            ),
        )
    }

    // [T-android-usage-capsule-time] Usage capsule closes the turn. Gated on
    // !isStreaming as well as on usage being present: a merged bubble whose
    // LAST row is still streaming carries the PREVIOUS turn's usage, and
    // showing that mid-stream would report a finish time for a turn that has
    // not finished.
    message.tokenUsage?.let { u ->
        if (!message.isStreaming) {
            out.add(FlatChatItem.AssistantUsage(message.id, u, message.completedAt))
        }
    }
    return out
}

// Most messages have a single text block. Preserve its exact String instead
// of copying the whole stream into a builder on each tick.
private fun ChatMessage.joinedMarkdown(): String {
    var first: String? = null
    var joined: StringBuilder? = null
    for (block in toolBlocks) {
        if (block.kind != "text" || block.content.isEmpty()) continue
        if (first == null) first = block.content else {
            if (joined == null) joined = StringBuilder(first)
            joined.append("\n\n").append(block.content)
        }
    }
    return joined?.toString() ?: first ?: content
}

internal fun withSuffix(item: FlatChatItem, n: Int): FlatChatItem = when (item) {
    is FlatChatItem.UserBubble -> FlatChatItem.UserBubble(item.message.copy(id = "${item.message.id}#$n"), item.precededByUser)
    is FlatChatItem.AgentCallbackCard -> FlatChatItem.AgentCallbackCard(item.message.copy(id = "${item.message.id}#$n"), item.callback)
    is FlatChatItem.ScheduledTaskCardItem -> FlatChatItem.ScheduledTaskCardItem(item.message.copy(id = "${item.message.id}#$n"), item.marker)
    is FlatChatItem.AssistantHeader -> item.copy(messageId = "${item.messageId}#$n")
    is FlatChatItem.AssistantText -> FlatChatItem.AssistantText(
        messageId = "${item.messageId}#$n",
        block = item.block,
        isStreaming = item.isStreaming,
        messageMarkdown = item.messageMarkdown,
    )
    is FlatChatItem.AssistantMarkdownBlock -> FlatChatItem.AssistantMarkdownBlock(
        messageId = "${item.messageId}#$n",
        parentBlockId = item.parentBlockId,
        rawText = item.rawText,
        blockIndex = item.blockIndex,
        isLastBlockOfMessage = item.isLastBlockOfMessage,
        messageIsStreaming = item.messageIsStreaming,
        messageMarkdown = item.messageMarkdown,
    )
    is FlatChatItem.AssistantThinking -> item.copy(messageId = "${item.messageId}#$n")
    is FlatChatItem.AssistantToolUse -> item.copy(messageId = "${item.messageId}#$n")
    is FlatChatItem.AssistantInfo -> item.copy(messageId = "${item.messageId}#$n")
    is FlatChatItem.AssistantTyping -> item.copy(messageId = "${item.messageId}#$n")
    is FlatChatItem.AssistantError -> item.copy(messageId = "${item.messageId}#$n")
    is FlatChatItem.AssistantUsage -> item.copy(messageId = "${item.messageId}#$n")
    is FlatChatItem.AssistantFooter -> FlatChatItem.AssistantFooter(
        messageId = "${item.messageId}#$n",
        copyText = item.copyText,
        tokenUsage = item.tokenUsage,
        completedAt = item.completedAt,
        hasPrecedingUser = item.hasPrecedingUser,
    )
    is FlatChatItem.AssistantLegacyContent -> FlatChatItem.AssistantLegacyContent(
        messageId = "${item.messageId}#$n",
        content = item.content,
        isStreaming = item.isStreaming,
        messageMarkdown = item.messageMarkdown,
    )
}
