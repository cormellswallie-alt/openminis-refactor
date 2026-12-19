package com.openminis.app.tools

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext

/** Elapsed milliseconds. No command text, paths or arguments are retained. */
data class ToolTiming(
    val argumentsMs: Long, val streamWaitMs: Long, val queueMs: Long,
    val runMs: Long, val finishMs: Long, val totalMs: Long,
    val setupMs: Long, val delayMs: Long, val route: String,
) {
    internal fun encode(): org.json.JSONArray = org.json.JSONArray()
        .put(argumentsMs).put(streamWaitMs).put(queueMs).put(runMs).put(finishMs)
        .put(totalMs).put(setupMs).put(delayMs).put(route)

    companion object {
        internal fun decode(a: org.json.JSONArray?): ToolTiming? {
            if (a == null || a.length() != 9) return null
            if ((0..7).any { a.optLong(it, -1) < 0 }) return null
            return ToolTiming(a.optLong(0), a.optLong(1), a.optLong(2), a.optLong(3), a.optLong(4),
                a.optLong(5), a.optLong(6), a.optLong(7), a.optString(8).take(32))
        }
    }
}

internal class ToolClock(private val now: () -> Long) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ToolClock>
    private val start = now()
    private var ready = start
    private var eligible = start
    private var started = start
    private var ended = start
    private var queued = 0L
    private var delay = 0L
    private var setup = 0L
    var route = "local"
    fun received() { ready = now(); eligible = ready }
    fun eligible() { eligible = now() }
    fun begin() { started = now() }
    fun end() { ended = now() }
    fun queued(ms: Long) { queued += ms.coerceAtLeast(0) }
    fun delayed(ms: Long) { delay += ms.coerceAtLeast(0) }
    fun setup(ms: Long) { setup += ms.coerceAtLeast(0) }
    fun snapshot(): ToolTiming {
        val t = now()
        return ToolTiming((ready-start).coerceAtLeast(0), (eligible-ready).coerceAtLeast(0),
            (started-eligible).coerceAtLeast(0)+queued, (ended-started-queued-delay).coerceAtLeast(0),
            (t-ended).coerceAtLeast(0), (t-start).coerceAtLeast(0), setup, delay, route)
    }
}

internal suspend fun currentToolClock() = currentCoroutineContext()[ToolClock]
