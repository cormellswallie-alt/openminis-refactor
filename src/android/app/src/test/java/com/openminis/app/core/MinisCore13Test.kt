package com.openminis.app.core

import com.openminis.app.data.*
import com.openminis.app.data.memory.MemoryPostings
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.provider.openai.GptMedia
import com.openminis.app.provider.JsonRequestBody
import com.openminis.app.sandbox.*
import com.openminis.app.ui.chat.*
import kotlinx.coroutines.runBlocking
import okio.Buffer
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Base64

class MinisCore13Test {
    @Before fun load() { assumeTrue(MinisCore.available) }
    @Test fun splitWideAndMalformedSequences() {
        for (n in 16380..16388) {
            val input = ("a".repeat(n) + "🚀文\ud801x\ud800\ud801\udc00\udc00").repeat(70)
            val body = JsonRequestBody(input)
            val bytes = input.toByteArray()
            assertEquals(bytes.size.toLong(), body.contentLength())
            assertArrayEquals(bytes, Buffer().also { body.writeTo(it) }.readByteArray())
        }
    }
    @Test fun replayMixedImagesAtChunkBoundary() {
        val m = GptMedia()
        for (n in 49150..49154) {
            val data = ByteArray(n) { it.toByte() }
            val tag = m.inline(data)
            val body = m.requestBody("[\"前缀😃$tag\",\"$tag\"]")
            val b64 = Base64.getEncoder().encodeToString(data)
            val expected = "[\"前缀😃$b64\",\"$b64\"]".toByteArray()
            assertArrayEquals(data, MinisCore.unbase64(b64))
            assertEquals(expected.size.toLong(), body.contentLength())
            repeat(2) { assertArrayEquals(expected, Buffer().also { body.writeTo(it) }.readByteArray()) }
        }
        assertNull(MinisCore.unbase64("@@@?"))
    }
    @Test fun memoryDoesNotMixSessions() {
        val rows = Array(40) { "OpenServer cache 测试 $it" }
        val a = Any()
        fun compare(key: Any, q: String) {
            val query = arrayOf(q.toByteArray())
            val r = MemoryPostings.rank(key, rows.copyOf(), query)!!
            assertArrayEquals(MinisCore.scores(query, rows.map { it.toByteArray() }.toTypedArray())!!, r, 0.0)
        }
        compare(a, "cache"); rows[5] = "new"; compare(a, "new")
        compare(a, "cache"); compare(Any(), "cache"); MemoryPostings.clear(); compare(a,"测")
    }
    @Test fun packedMatchesIndividualCounts() {
        val messages = List(512) { "第 $it 条消息 Hello 👋 data value" }
        var total = 0
        val ends = IntArray(messages.size) { total += messages[it].length; total }
        val text = messages.joinToString("").toCharArray()
        val expected = IntArray(messages.size) { MinisCore.count(messages[it].toByteArray(), 2) }
        assertArrayEquals(expected, MinisCore.packedCounts(text, ends, messages.size, 2))
        assertNull(MinisCore.packedCounts(text, intArrayOf(total, 1), 2, 2))
    }

    @Test fun tokenPrefixInvalidatesOnContentAndEncoding() = runBlocking {
        val source = List(133) { LLMMessage(LLMMessage.Role.USER,"数据 😀 text $it") }
        val changed = source.toMutableList().apply { set(34, source[2].copy(content="replacement".repeat(15))) }
        for (model in listOf("gpt-4o", "gpt-4")) {
            for (rows in listOf(source, source.take(40), changed, changed.drop(12))) {
                ModelTokenMeter.prepare(rows,model)
                val expected = rows.sumOf { ModelTokenMeter.history(listOf(it),model) }
                assertEquals(expected, ModelTokenMeter.history(rows,model))
                assertEquals(expected, ModelTokenMeter.history(rows,model))
            }
        }
        ModelTokenMeter.trim()
    }
    @Test fun shellLinesAndLargeResult() {
        val prefix = "a\n\r\n\n中文😀\n".repeat(1000)
        val text = prefix + "f".repeat(500007) + "\ntrailing"
        val result = BoundedHeadTailBuffer(500000)
        val lines = mutableListOf<String>()
        ProcessOutputPipe.drain(ByteArrayInputStream(text.toByteArray()), result, {}) { lines.add(it) }
        assertEquals(BoundedHeadTailBuffer(500000).apply { append(text) }.toString(),result.toString())
        assertEquals(prefix.split('\n').dropLast(1),lines.dropLast(1))
        assertEquals(BoundedHeadTailBuffer(500000).apply { append("f".repeat(500007)) }.toString(),lines.last())
        val path = File.createTempFile("out",".txt")
        try { ContextOffload.writeOutput(path,text); assertEquals(text,path.readText()) } finally { path.delete() }
    }
    @Test fun streamRewriteAndCloseFence() = runBlocking {
        val state = IncrementalParseState()
        val code = "```kotlin\n"+"val msg = \"测试\"\n\n".repeat(230)
        for (c in listOf(code,code+"a",code+"ab",code.replaceFirst("测试","重写"),code+"`",code+"``",code+"```\n\n**ok**",code.replace("\n","\r\n"))) {
            val blocks = parseMarkdownIncremental(c, state)
            val fresh = parseMarkdownBlocks(c)
            assertEquals(fresh.map { it.raw },blocks.map { it.raw })
            assertEquals(fresh.filterIsInstance<MdBlock.CodeBlock>().map { it.code },blocks.filterIsInstance<MdBlock.CodeBlock>().map { it.code })
        }
    }
}
