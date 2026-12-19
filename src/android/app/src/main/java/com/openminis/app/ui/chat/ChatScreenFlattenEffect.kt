package com.openminis.app.ui.chat

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openminis.app.diagnostics.PerfLongCtx
import com.openminis.app.diagnostics.StreamJitterProbe
import com.openminis.app.diagnostics.StreamPerfMonitor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

/**
 * Leading- and trailing-edge throttle: emits the very first item immediately (zero initial lag),
 * coalesces bursts within [windowMs], and guarantees the latest trailing item is always emitted
 * once the window elapses or upstream completes.
 *
 * Unlike `Flow.sample(windowMs)` — which delays the first emission by a full window and drops
 * updates if restarted before the tick — this ensures session opens, newly sent messages, and
 * tool-detail sheets see fresh state immediately while keeping streaming updates bounded.
 */
internal fun <T> Flow<T>.throttleLeadingTrailing(windowMs: Long): Flow<T> = channelFlow {
    if (windowMs <= 0L) {
        collect { send(it) }
        return@channelFlow
    }
    val emptySentinel = Any()
    val pending = AtomicReference<Any?>(emptySentinel)
    val lock = Mutex()
    var inWindow = false
    var windowJob: Job? = null

    collect { value ->
        val shouldEmitNow = lock.withLock {
            if (inWindow) {
                pending.set(value)
                false
            } else {
                inWindow = true
                pending.set(emptySentinel)
                true
            }
        }
        if (shouldEmitNow) {
            send(value)
            windowJob = launch {
                while (true) {
                    delay(windowMs)
                    val next = lock.withLock {
                        val buffered = pending.getAndSet(emptySentinel)
                        if (buffered === emptySentinel) {
                            inWindow = false
                            null
                        } else {
                            buffered
                        }
                    } ?: break
                    @Suppress("UNCHECKED_CAST")
                    send(next as T)
                }
            }
        }
    }

    windowJob?.cancelAndJoin()
    val trailing = lock.withLock {
        inWindow = false
        pending.getAndSet(emptySentinel)
    }
    if (trailing !== emptySentinel) {
        @Suppress("UNCHECKED_CAST")
        send(trailing as T)
    }
}

/**
 * Computes whether any assistant message (persisted or live-streamed) has floating tool blocks
 * and derives the bottom reserve padding so the list stays clear of [FloatingToolStatusBar].
 */
@Composable
internal fun rememberBottomReserveForFloatingTools(
    window: ChatRenderWindow,
    viewModel: ChatViewModel,
    scroll: ChatScrollController,
): Dp {
    val stream = viewModel.streamingById.collectAsStateWithLifecycle()
    val hasFloatingTools by remember(window, stream) {
        derivedStateOf(structuralEqualityPolicy()) { window.hasTools(stream.value) }
    }

    // [m3-expressive] The live tool bar no longer floats over the transcript — it is
    // laid out in ChatStatusDeck *below* the list — so the list only needs a small
    // breathing gap. `hasFloatingTools` is still observed so the reserve-change
    // follow logic below keeps pinning to bottom when the deck appears.
    val bottomReserve = if (hasFloatingTools) 12.dp else 16.dp

    LaunchedEffect(bottomReserve) {
        val lastAppend = scroll.lastUserAppendMsState.value
        val sendGrace = lastAppend > 0L && (System.currentTimeMillis() - lastAppend) in 0..SEND_FOLLOW_GRACE_MS
        if (!scroll.userScrolledAwayState.value && (scroll.isNearBottom.value || sendGrace)) {
            val reason = if (!scroll.isNearBottom.value) "send-grace" else "near-bottom"
            scroll.tracedScrollToItem("reserve-change/$reason", 0, 0)
        }
    }

    return bottomReserve
}

/**
 * [T-android-stream-pipeline-incremental] Off-main incremental message flattener with frozen/live
 * prefix reuse, parallel viewport markdown prewarm, and key-deduped trailing-row pin.
 */
@Composable
internal fun rememberFlattenedChatItems(
    sessionId: String,
    messages: List<ChatMessage>,
    viewModel: ChatViewModel,
    listState: LazyListState,
    scroll: ChatScrollController,
    voiceScreenItems: VoiceScreenItemsHolder,
    lastColdPrewarmMsState: MutableState<Long>,
): State<ChatRowSnapshot> {
    val projection = remember(sessionId, viewModel) { ChatRowProjection() }
    val snapshot = remember(projection) { mutableStateOf(ChatRowSnapshot(emptyList(), emptyMap(), 0, false)) }
    val prewarmMarkdown = rememberMarkdownPrewarmer()

    LaunchedEffect(messages, projection) {
        var streamWasActive = false
        try {
            viewModel.streamingById
                .throttleLeadingTrailing(80L)
                .conflate()
                .collect { stream ->
                    val tickStartNs = System.nanoTime()
                    if (stream.isNotEmpty() && !streamWasActive) {
                        streamWasActive = true
                        StreamPerfMonitor.turnStart(sessionId)
                    }
                    val cold = snapshot.value.rows.isEmpty()
                    if (cold && stream.isEmpty()) {
                        PerfLongCtx.step(sessionId, "buildFlatChatItems.start", "msgCount=${messages.size}")
                    }
                    val next = withContext(Dispatchers.Default) {
                        projection.render(messages, stream, sessionId)
                    }
                    // The snapshot is an identity token. Never run List.equals / Map.equals
                    // across the frozen prefix on the UI thread, even for same-size edits.
                    snapshot.value = next
                    scroll.flatRowIndexByKey.value = next.index
                    voiceScreenItems.items = next.rows
                    val elapsed = System.nanoTime() - tickStartNs
                    val buildMs = elapsed / 1_000_000
                    val liveCount = next.rows.size - next.frozenCount
                    if (stream.isEmpty() && !next.frozenReused) {
                        if (cold || buildMs >= 50) {
                            PerfLongCtx.step(
                                sessionId,
                                if (cold) "buildFlatChatItems.firstBuild" else "buildFlatChatItems.slow",
                                "msgCount=${messages.size} rowCount=${next.rows.size} buildMs=$buildMs",
                            )
                            if (next.rows.size > 3000) {
                                PerfLongCtx.step(sessionId, "buildFlatChatItems.highRowCount",
                                    "rowCount=${next.rows.size} threshold=3000 msgCount=${messages.size}")
                            }
                        }
                        launch(Dispatchers.Default) {
                            val raws = collectViewportPrewarmFragments(next.rows)
                            if (raws.isNotEmpty()) {
                                val start = System.nanoTime()
                                prewarmMarkdown(raws)
                                val ms = (System.nanoTime() - start) / 1_000_000
                                lastColdPrewarmMsState.value = ms
                                PerfLongCtx.step(sessionId, "coldPrewarm.done",
                                    "rows=${raws.size} chars=${raws.sumOf { it.length }} prewarmMs=$ms")
                            }
                        }
                    }
                    StreamJitterProbe.flatten(
                        ms = buildMs, frozenReused = next.frozenReused,
                        frozen = next.frozenCount, live = liveCount, streamEmpty = stream.isEmpty(),
                    )
                    StreamPerfMonitor.tick(
                        flattenNanos = elapsed, frozenReused = next.frozenReused,
                        frozenRows = next.frozenCount, liveRows = liveCount,
                    )
                    if (stream.isEmpty() && streamWasActive) {
                        streamWasActive = false
                        StreamPerfMonitor.turnEnd()
                    }
                }
        } finally {
            if (streamWasActive) StreamPerfMonitor.turnEnd()
        }
    }

    TrailingRowPin(snapshot, viewModel, listState, scroll)
    return snapshot
}

@Composable
private fun TrailingRowPin(
    snapshot: State<ChatRowSnapshot>,
    viewModel: ChatViewModel,
    listState: LazyListState,
    scroll: ChatScrollController,
) {
    // T304 + [T-android-queued-bubble-behind-toolbar] Key-deduped pin on newly arrived trailing rows.
    var lastTrailingPinKey by remember(snapshot) { mutableStateOf<String?>(null) }
    val candidate by remember(snapshot) {
        derivedStateOf(structuralEqualityPolicy()) {
            snapshot.value.rows.lastOrNull()?.takeIf {
                it is FlatChatItem.AssistantToolUse || it is FlatChatItem.AssistantTyping ||
                    (it is FlatChatItem.UserBubble && it.message.isQueued)
            }
        }
    }
    val newest = candidate ?: return
    LaunchedEffect(newest) {
        if (newest.key == lastTrailingPinKey) return@LaunchedEffect
        if (scroll.userScrolledAwayState.value || listState.isScrollInProgress) return@LaunchedEffect
        if (System.currentTimeMillis() - scroll.lastInterruptMsState.value < 1000L) return@LaunchedEffect

        val lastAppend = scroll.lastUserAppendMsState.value
        val sendGrace = lastAppend > 0L && (System.currentTimeMillis() - lastAppend) <= SEND_FOLLOW_GRACE_MS
        val streamingActive = viewModel.isStreaming.value && !scroll.userScrolledAwayState.value
        if (!sendGrace && !streamingActive) return@LaunchedEffect

        lastTrailingPinKey = newest.key
        scroll.tracedScrollToItem("trailing-row/${newest.contentType}", 0, 0)
    }
}

/**
 * Collects all non-thinking, non-info tool blocks across persisted messages plus the live
 * streaming side-channel without forcing ChatScreen to recompose on every token.
 */
@Composable
internal fun rememberLiveToolBlocks(
    window: ChatRenderWindow,
    viewModel: ChatViewModel,
): State<List<AssistantBlock>> {
    val stream = viewModel.streamingById.collectAsStateWithLifecycle()
    // Compare only tool deltas. Never publish a stale sheet list after its pill
    // has appeared. Same-id status and body edits participate in equality.
    val changes = remember(window, stream) {
        derivedStateOf(structuralEqualityPolicy()) { window.toolChanges(stream.value) }
    }
    return remember(window, changes) {
        derivedStateOf(referentialEqualityPolicy()) { window.tools(changes.value) }
    }
}

private fun collectViewportPrewarmFragments(rows: List<FlatChatItem>): List<String> {
    val prewarmRowLimit = 16
    val prewarmCharBudget = 96_000
    val raws = mutableListOf<String>()
    var charSum = 0
    for (item in rows.asReversed()) {
        if (raws.size >= prewarmRowLimit || charSum >= prewarmCharBudget) break
        val raw = (item as? FlatChatItem.AssistantMarkdownBlock)?.rawText ?: continue
        raws.add(raw)
        charSum += raw.length
    }
    return raws
}
