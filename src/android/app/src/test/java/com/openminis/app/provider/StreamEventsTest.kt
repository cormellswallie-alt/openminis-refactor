package com.openminis.app.provider

import java.io.IOException
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.*
import org.junit.Test

class StreamEventsTest {
    private fun pieces(wire: String, max: Long) = StreamEvents(object : ForwardingSource(Buffer().writeUtf8(wire)) {
        override fun read(sink: Buffer, byteCount: Long) = super.read(sink, minOf(byteCount, max))
    }.buffer())

    @Test fun splitBomUtf8CrLfAndNestedMultilineWithoutSeparators() {
        val first = """{"a":[{"x":"中🌍\"}\\"}"""
        val last = """,{"y":"é"}]}"""
        for (eol in listOf("\r\n", "\n", "\r")) {
            val wire = listOf("\uFEFFevent: one", ":心跳", "id: 123", "data:$first", "data: $last",
                "data: {\"n\":2}", "event: done", "data:  [DONE] \t").joinToString(eol)
            for (limit in listOf(1L, 2L, 3L, 7L, 8192L)) {
                val events = pieces(wire, limit)
                assertEquals("$first\n$last", events.next())
                assertEquals("one", events.event)
                assertEquals("{\"n\":2}", events.next())
                assertNull(events.event)
                assertEquals("[DONE]", events.next())
                assertEquals("done", events.event)
                assertNull(events.next())
            }
        }
    }

    @Test fun emptyDataSpacingIgnoredFieldsAndErrorBoundaries() {
        val wire = "event: ignored\n\ndatax: no\n: heartbeat\ndata\ndata:  a:b\ndata:\n" +
            "event:error\ndata:bad\n\nevent\ndata: final"
        val events = pieces(wire, 1)
        assertEquals("\n a:b\n", events.next())
        assertNull(events.event)
        assertEquals("bad", events.next())
        assertEquals("error", events.event)
        assertEquals("final", events.next())
        assertEquals("", events.event)
        assertNull(events.next())
    }

    @Test fun noExtraReadBeforeCompletePayloadAndIoFailureIsNotEof() {
        for (frame in listOf("data: {}\n", "data: {}\r", "data: {}\r\n\r\n", "data: {\ndata: }\n", "data: [DONE]\n")) {
            val wire = Buffer().writeUtf8(frame)
            val source = object : ForwardingSource(wire) {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (wire.exhausted()) throw IOException("blocked after frame")
                    return super.read(sink, byteCount)
                }
            }.buffer()
            val events = StreamEvents(source)
            assertEquals(frame.trimEnd().removePrefix("data: ").replace("\ndata: ", "\n"), events.next())
            assertThrows(IOException::class.java) { events.next() }
        }
    }

    @Test fun malformedObjectDoesNotConsumeTheFollowingRelayFrame() {
        for (limit in listOf(1L, 8192L)) {
            val events = pieces("event: bad\ndata: {{}\ndata: {}\ndata: [DONE]\n", limit)
            assertEquals("{{}", events.next())
            assertEquals("bad", events.event)
            assertEquals("{}", events.next())
            assertNull(events.event)
            assertEquals("[DONE]", events.next())
            assertNull(events.next())
        }
    }

    @Test fun largePayloadSpansManySegmentsAndFinalLineHasNoNewline() {
        val json = "{\"blob\":\"" + "ab中🙂".repeat(35000) + "\"}"
        val events = pieces("data:$json\r\n\r\ndata: {\"tail\":true}", 509)
        assertEquals(json, events.next())
        assertEquals("{\"tail\":true}", events.next())
        assertNull(events.next())
    }
}
