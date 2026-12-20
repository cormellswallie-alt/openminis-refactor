package com.openminis.app.provider

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.job
import okhttp3.Call
import okio.BufferedSource
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8

/** Register before execute so cancellation also interrupts a blocking socket read. */
@OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)
internal fun CoroutineScope.cancelCallOnStop(call: Call) {
    coroutineContext.job.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
        if (cause != null) call.cancel()
    }
}

/** JSON SSE only. Scan the response's existing Okio buffer, decoding just the
 * values. A line delimiter cannot occur within a UTF-8 multibyte sequence. */
internal class StreamEvents(private val source: BufferedSource) {
    private val buffer = source.buffer
    private var first = true
    private var skipLf = false
    var event: String? = null
        private set

    /** Parse only complete, already resident data lines. Never pull more bytes to form a batch. */
    suspend fun drainDeltas(mode: Int, consume: suspend (Int, String, String) -> Unit): Boolean {
        if (skipLf || !com.openminis.app.core.MinisCore.available) return false
        if (buffer.size == 0L && !source.request(1)) return false
        if (buffer.size < 48 || buffer[0] != DATA[0]) return false
        val bytes = buffer.snapshot(minOf(32768L, buffer.size).toInt()).toByteArray()
        val batch = com.openminis.app.core.MinisCore.deltas(bytes, mode) ?: return false
        val input = java.nio.ByteBuffer.wrap(batch).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val consumed = input.int
        check(consumed in 1..bytes.size)
        buffer.skip(consumed.toLong())
        event = null
        first = false
        while (input.hasRemaining()) {
            val kind = input.get().toInt()
            val idSize = input.short.toInt() and 65535
            val length = input.int
            val pos = input.position()
            val id = if (idSize == 0) "" else batch.decodeToString(pos, pos + idSize)
            val end = pos + idSize + length
            consume(kind, batch.decodeToString(pos + idSize, end), id)
            input.position(end)
        }
        return true
    }

    fun next(): String? {
        var data: String? = null
        var joined: StringBuilder? = null
        var depth = 0
        event = null
        while (true) {
            // A CR is already a delimiter. Waiting for a possible LF here on
            // the previous iteration would stall a complete CR-only frame.
            if (skipLf) {
                skipLf = false
                if (source.request(1) && buffer[0] == LF) buffer.skip(1)
            }
            val end = source.indexOfElement(EOL)
            if (end < 0 && buffer.size == 0L) return joined?.toString() ?: data
            var size = if (end < 0) buffer.size else end
            if (first) {
                first = false
                if (buffer.rangeEquals(0, BOM)) {
                    buffer.skip(3)
                    size -= 3
                }
            }
            if (size == 0L) {
                consumeEol()
                if (data != null) return joined?.toString() ?: data
                event = null
                continue
            }
            val field = when {
                buffer[0] == DATA[0] && matches(DATA, size) -> DATA
                buffer[0] == EVENT[0] && matches(EVENT, size) -> EVENT
                else -> {
                    buffer.skip(size)
                    consumeEol()
                    continue
                }
            }
            var prefix = minOf(size, field.size + 1L)
            if (prefix < size && buffer[prefix] == SPACE) prefix++
            // Keep an adjacent field in the source. This also recovers after a
            // malformed object when a relay omits its blank separator.
            if (data != null && (field === EVENT || (joined == null && data.trimEnd().endsWith('}') &&
                    startsNextPayload(prefix, size)))) return joined?.toString() ?: data
            buffer.skip(prefix)
            size -= prefix
            val value = buffer.readUtf8(size)
            consumeEol()
            if (field === EVENT) {
                event = value
                continue
            }
            if (data == null) {
                data = value
                if (value.firstOrNull() != '{' && value.trim() == "[DONE]") return "[DONE]"
            } else {
                if (joined == null) joined = StringBuilder(data.length + 1 + value.length).append(data)
                joined.append('\n').append(value)
            }
            // Common case: consume an already buffered blank separator. No
            // lookahead into the network, even for a relay omitting blanks.
            if (!skipLf && buffer.size > 0 && (buffer[0] == LF || buffer[0] == CR)) {
                consumeEol()
                return joined?.toString() ?: data
            }
            // A fresh data object after '}' cannot be part of the same JSON
            // value. Check already buffered bytes only, without another read.
            if (value.endsWith('}') && buffer.rangeEquals(0, DATA_PREFIX) &&
                startsNextPayload(DATA_PREFIX.size.toLong(), buffer.size)) {
                return joined?.toString() ?: data
            }
            depth = objectDepth(value, depth)
            if (depth == 0 && value.trimEnd().endsWith('}')) return joined?.toString() ?: data
        }
    }

    private fun startsNextPayload(offset: Long, end: Long): Boolean {
        var i = offset
        while (i < end && (buffer[i] == SPACE || buffer[i] == TAB)) i++
        return i < end && (buffer[i] == OPEN || (end - i >= DONE.size && buffer.rangeEquals(i, DONE)))
    }

    private fun matches(name: ByteString, size: Long): Boolean =
        size >= name.size && (size == name.size.toLong() || buffer[name.size.toLong()] == COLON) &&
            buffer.rangeEquals(0, name)

    private fun consumeEol() {
        if (buffer.size == 0L) return // unterminated final line
        if (buffer.readByte() == CR) {
            if (buffer.size == 0L) skipLf = true
            else if (buffer[0] == LF) buffer.skip(1)
        }
    }

    // Only for missing/unbuffered separators. Track nested braces once per
    // line, ignoring escaped quotes and braces in JSON strings. A literal LF
    // cannot occur inside a JSON string. Validation stays with the vendor.
    private fun objectDepth(text: String, initial: Int): Int {
        var depth = initial
        var quoted = false
        var i = 0
        while (i < text.length) {
            when (text[i++]) {
                '\\' -> if (quoted) i++
                '"' -> quoted = !quoted
                '{', '[' -> if (!quoted) depth++
                '}', ']' -> if (!quoted) depth--
            }
        }
        return depth
    }

    private companion object {
        val DATA = "data".encodeUtf8()
        val DATA_PREFIX = "data:".encodeUtf8()
        val DONE = "[DONE]".encodeUtf8()
        val EVENT = "event".encodeUtf8()
        val EOL = "\r\n".encodeUtf8()
        val BOM = "\uFEFF".encodeUtf8()
        const val TAB: Byte = 9
        const val OPEN: Byte = 123
        const val LF: Byte = 10
        const val CR: Byte = 13
        const val SPACE: Byte = 32
        const val COLON: Byte = 58
    }
}
