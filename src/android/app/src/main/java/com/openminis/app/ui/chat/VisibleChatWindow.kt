package com.openminis.app.ui.chat

internal data class VisibleChatWindow(val messages: List<ChatMessage>, val hasOlder: Boolean)

/**
 * Preserve the original short-session threshold after removing internal bridges.
 * One extra visible item proves there is another page. The common case scans
 * just the tail and never retains a mutable subList or a hidden history prefix.
 */
internal fun visibleChatWindow(raw: List<ChatMessage>, cap: Int): VisibleChatWindow {
    val limit = cap.coerceAtLeast(0)
    val threshold = maxOf(ChatViewModel.LONG_SESSION_THRESHOLD, limit)
    val short = raw.size <= threshold
    if (short && raw.none { it.isInternalBridge }) return VisibleChatWindow(raw, false)
    val tail = ArrayList<ChatMessage>(minOf(threshold, raw.size))
    for (i in raw.indices.reversed()) {
        val message = raw[i]
        if (message.isInternalBridge) continue
        if (tail.size == threshold) {
            if (tail.size > limit) tail.subList(limit, tail.size).clear()
            tail.reverse()
            return VisibleChatWindow(tail, true)
        }
        tail.add(message)
    }
    tail.reverse()
    return VisibleChatWindow(tail, false)
}
