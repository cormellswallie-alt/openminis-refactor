package com.openminis.app.data.model

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class ToolArgumentBufferTest {
    @Test fun `saved prefixes are immutable while another producer appends unicode`() {
        val queue = ArrayBlockingQueue<LLMStreamChunk.ToolInputDelta>(7)
        val source = ToolArgumentBuffer()
        val fragments = listOf("f", "山🌲", "\r\n", "\\u1234", "[]", "α", "")
        val writer = thread(isDaemon = true) {
            repeat(1024) { i ->
                source.append(fragments[i % fragments.size])
                queue.put(source.snapshot("x"))
            }
        }
        val expected = StringBuilder()
        val saved = mutableListOf<LLMStreamChunk.ToolInputDelta>()
        repeat(1024) { i ->
            val delta = checkNotNull(queue.poll(10, TimeUnit.SECONDS))
            expected.append(fragments[i % fragments.size])
            assertEquals(expected.toString(), delta.accumulated)
            if (i < 5) saved.add(delta)
        }
        writer.join(2000)
        assertFalse(writer.isAlive)
        assertEquals(expected.toString(), source.toString())
        saved.forEachIndexed { i, delta ->
            val text = fragments.take(i + 1).joinToString("")
            assertEquals(LLMStreamChunk.ToolInputDelta("x", text), delta)
            assertEquals(text, delta.copy(id = "other").accumulated)
            assertEquals(delta.copy().hashCode(), delta.hashCode())
        }
    }

    @Test fun `interleaving calls and replacement arguments keep earlier events valid`() {
        val left = ToolArgumentBuffer()
        val right = ToolArgumentBuffer()
        left.append("{\"a\":")
        val first = left.snapshot("a")
        right.append("{\"b\":2}")
        left.append("1}")
        val old = left.snapshot("a")
        val next = ToolArgumentBuffer().apply { append("{}") }.snapshot("a")
        assertEquals("{\"a\":", first.accumulated)
        assertEquals("{\"b\":2}", right.snapshot("b").accumulated)
        assertEquals("{\"a\":1}", old.accumulated)
        assertEquals("{}", next.accumulated)
    }
}
