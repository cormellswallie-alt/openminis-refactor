package com.openminis.app.provider

import com.openminis.app.core.MinisCore
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink
import okio.utf8Size

internal val JSON_MEDIA_TYPE = "application/json".toMediaType()
private val JSON_UTF8 = "application/json; charset=utf-8".toMediaType()
// Bound the extra array to 3 MiB (three bytes per UTF-16 code unit).
// Keep typical text/tool histories on the platform's single-pass encoder.
private const val MAX_EAGER_CHARS = 1024 * 1024
private const val WRITE_SIZE = 16 * 1024

/** Fixed-length, replayable. Use platform encoding for ordinary requests.
 * Larger bodies retain the serialized String and encode on demand. */
internal class JsonRequestBody(json: String, includeCharset: Boolean = false) : RequestBody() {
    private val type = if (includeCharset) JSON_UTF8 else JSON_MEDIA_TYPE
    private val bytes = if (json.length <= MAX_EAGER_CHARS) json.toByteArray(Charsets.UTF_8) else null
    private val text = if (bytes == null) json else ""
    private val length = bytes?.size?.toLong() ?: text.jsonUtf8Size()

    override fun contentType() = type
    override fun contentLength() = length
    override fun writeTo(sink: BufferedSink) {
        if (bytes == null) {
            sink.writeJsonRange(text, 0, text.length)
            return
        }
        // RealBufferedSink copies the entire supplied range before emitting.
        var offset = 0
        while (offset < bytes.size) {
            val count = minOf(WRITE_SIZE, bytes.size - offset)
            sink.write(bytes, offset, count)
            offset += count
        }
    }
}

// Large code blocks and base64 often have long ASCII runs. Test eight
// UTF-16 units at a time. The first mixed block and the entire remainder
// go to Okio so a surrogate pair never straddles the two counters.
internal fun String.jsonUtf8Size(): Long {
    if (length >= 131072 && MinisCore.available) {
        val size = MinisCore.wireSize(this, 0, length)
        if (size >= length) return size
    }
    var i = 0
    while (i <= length - 8) {
        val mask = this[i].code or this[i + 1].code or this[i + 2].code or this[i + 3].code or
            this[i + 4].code or this[i + 5].code or this[i + 6].code or this[i + 7].code
        if (mask >= 128) break
        i += 8
    }
    return i + utf8Size(i, length)
}

/** Also used for JSON slices around streamed media. All encoding state is
 * per write so redirects/replays always start at the first byte. */
internal fun BufferedSink.writeJsonRange(json: String, start: Int, end: Int) {
    if (end - start <= WRITE_SIZE) {
        writeUtf8(json, start, end)
        return
    }
    if (end - start >= 131072 && MinisCore.available) {
        val buffer = ByteArray(12288 * 3)
        var pos = start
        while (pos < end) {
            var last = pos + minOf(end - pos, 12288)
            if (last < end && json[last - 1].isHighSurrogate() && json[last].isLowSurrogate()) last--
            val n = MinisCore.utf8(json, pos, last - pos, buffer)
            if (n > 0) write(buffer, 0, n) else writeUtf8(json, pos, last)
            pos = last
        }
        return
    }
    val encoder = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPLACE)
    val input = CharBuffer.allocate(8192)
    val output = ByteBuffer.allocate(input.capacity() * 3)
    var offset = start
    while (offset < end) {
        var limit = offset + minOf(input.capacity(), end - offset)
        // A trailing high surrogate makes CharsetEncoder ask for another char,
        // even for a malformed pair. Finish independent UTF-8 blocks explicitly.
        if (limit < end && json[limit - 1].isHighSurrogate() && json[limit].isLowSurrogate()) limit--
        json.toCharArray(input.array(), 0, offset, limit)
        input.clear()
        input.limit(limit - offset)
        output.clear()
        encoder.reset()
        check(encoder.encode(input, output, true).isUnderflow && !input.hasRemaining())
        check(encoder.flush(output).isUnderflow)
        write(output.array(), 0, output.position())
        offset = limit
    }
}
