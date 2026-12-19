package com.openminis.app.provider

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import okio.ForwardingSink
import okio.blackholeSink
import okio.buffer
import org.junit.Assert.*
import org.junit.Test

class JsonRequestBodyTest {
    @Test fun fixedLengthReplayMatchesOriginalUtf8AndVendorContentTypes() {
        for (text in listOf("", "{}", "中🌍\r\n", "a".repeat(16383) + "🌍" + "👍字".repeat(400000),
                "a".repeat(8191) + "\uD800-\uDC00" + "测".repeat(1100000) + "\uD800")) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            for (charset in listOf(false, true)) {
                val body = JsonRequestBody(text, includeCharset = charset)
                val type = "application/json".toMediaType()
                assertEquals(if (charset) text.toRequestBody(type).contentType() else type, body.contentType())
                assertEquals(bytes.size.toLong(), body.contentLength())
                assertFalse(body.isOneShot())
                repeat(2) {
                    val sink = Buffer()
                    body.writeTo(sink)
                    assertArrayEquals(bytes, sink.readByteArray())
                }
            }
        }
    }

    @Test fun asciiRunsAndUnicodeAtEveryCountingBoundaryMatchWireLength() {
        val head = "a".repeat(1024 * 1024)
        for (n in 1..8) {
            for (tail in listOf("", "🌍é中")) {
                val text = head + "b".repeat(n) + tail
                assertEquals(text.toByteArray().size.toLong(), JsonRequestBody(text).contentLength())
            }
        }
    }

    @Test fun mediaRangesWithNonzeroOffsetsMatchOriginalSubstrings() {
        val prefix = "前缀🌍"
        val part = "a".repeat(8191) + "🌍" + "这是一段文本".repeat(4000)
        val sink = Buffer()
        sink.writeJsonRange(prefix + part + "suffix", prefix.length, prefix.length + part.length)
        assertArrayEquals(part.toByteArray(), sink.readByteArray())
    }

    @Test fun largeRequestsEmitBoundedSegments() {
        val body = JsonRequestBody("测".repeat(1500000))
        var total = 0L
        val sink = object : ForwardingSink(blackholeSink()) {
            override fun write(source: Buffer, byteCount: Long) {
                assertTrue(source.size <= 64 * 1024)
                total += byteCount
                super.write(source, byteCount)
            }
        }.buffer()
        sink.use { body.writeTo(it) }
        assertEquals(body.contentLength(), total)
    }
}
