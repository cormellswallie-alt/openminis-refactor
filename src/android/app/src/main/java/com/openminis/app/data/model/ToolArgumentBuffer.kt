package com.openminis.app.data.model

/**
 * One append-only buffer per call. Replacement arguments or a new call always
 * get a new buffer, so a queued event can never observe a reset. Lock only the
 * append / copy itself, never a channel send, JSON parse or UI callback.
 */
internal class ToolArgumentBuffer {
    private val value = StringBuilder()
    val length: Int get() = synchronized(this) { value.length }
    fun isEmpty() = length == 0
    fun isNotEmpty() = length != 0
    @Synchronized fun isBlank() = value.isBlank()
    fun isNotBlank() = !isBlank()
    @Synchronized fun append(part: String) { value.append(part) }
    fun snapshot(id: String) = LLMStreamChunk.ToolInputDelta(id, this, length)
    @Synchronized fun prefix(end: Int): String = value.substring(0, end)
    @Synchronized override fun toString(): String = value.toString()
}
