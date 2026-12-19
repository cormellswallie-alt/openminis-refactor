package com.openminis.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatRowProjectionTest {
    private fun user(id: String, body: String = id) = ChatMessage(id, "user", body)
    private fun text(s: String) = AssistantBlock("t", "text", s)
    private fun assistant(id: String, s: String) = ChatMessage(id, "assistant", s, toolBlocks = listOf(text(s)))
    private fun live(s: String) = StreamingDelta(s, listOf(text(s)), false)
    private val callback = user("cb", "<agent_callback kind=\"finished\" job=\"j\">done</agent_callback>")
    private val system = ChatMessage("sys", "system", "")

    // Compare actual payloads across independent builds, not identity-based equals.
    private fun payload(row: FlatChatItem): Any = when (row) {
        is FlatChatItem.AssistantMarkdownBlock -> listOf(row.rawText, row.messageMarkdown,
            row.messageIsStreaming, row.isLastBlockOfMessage, row.isStreaming)
        is FlatChatItem.AssistantFooter -> listOf(row.copyText, row.hasPrecedingUser, row.completedAt, row.tokenUsage)
        is FlatChatItem.AssistantLegacyContent -> listOf(row.content, row.messageMarkdown, row.isStreaming)
        else -> row
    }

    private fun verify(p: ChatRowProjection, base: List<ChatMessage>, stream: Map<String, StreamingDelta>): ChatRowSnapshot {
        val frame = p.render(base, stream)
        val expected = buildFlatChatItems(mergeStreamingOverlay(base, stream))
        assertEquals(expected.map { it.key to it.contentType }, frame.rows.map { it.key to it.contentType })
        assertEquals(expected.map(::payload), frame.rows.map(::payload))
        assertEquals(expected.size, frame.index.size)
        assertEquals(expected.indices.associateBy { expected[it].key }, frame.index)
        assertEquals(frame.index.size, frame.index.entries.toSet().size)
        return frame
    }

    @Test fun `across the split a resume hides footer and coalesces previous markdown`() {
        val p = ChatRowProjection()
        val base = listOf(user("u"), assistant("a", "one\n\ntwo"), system, callback, assistant("b", ""))
        val frame = verify(p, base, mapOf("b" to live("x\n\ny")))
        assertFalse("footer:a" in frame.index)
        assertFalse("header:b" in frame.index)
        assertFalse("mdblock:a:t:1" in frame.index)
        assertTrue("mdblock:b:t:1" in frame.index)
        val changed = verify(p, base, mapOf("b" to live(callback.content)))
        assertTrue("footer:a" in changed.index)
        assertFalse(changed.frozenReused)
        verify(p, base, mapOf("b" to live("new")))
    }

    @Test fun `equal length live correction updates raw text and parent copy without mutating old frames`() {
        val p = ChatRowProjection()
        val base = listOf(user("u"), assistant("a", ""))
        val a = verify(p, base, mapOf("a" to live("A\n\nold")))
        val b = verify(p, base, mapOf("a" to live("A\n\nnew")))
        assertTrue(b.frozenReused)
        assertSame(a.rows.first(), b.rows.first())
        assertNotEquals(a.rows, b.rows)
        assertEquals("old", (a.rows.last() as FlatChatItem.AssistantMarkdownBlock).rawText)
        assertEquals("A\n\nnew", b.rows.filterIsInstance<FlatChatItem.AssistantMarkdownBlock>().first().messageMarkdown)
        assertNotEquals(FlatChatItem.AssistantFooter("a", "old"), FlatChatItem.AssistantFooter("a", "new"))
        assertNotEquals(FlatChatItem.AssistantLegacyContent("a", "old", false), FlatChatItem.AssistantLegacyContent("a", "new", false))
        val final = verify(p, listOf(base.first(), assistant("a", "A\n\nend")), emptyMap())
        assertEquals("A\n\nend", (final.rows.last() as FlatChatItem.AssistantFooter).copyText)
    }

    @Test fun `prepend trim bridge and queued corrections recompute neighbors while retaining unrelated rows`() {
        val p = ChatRowProjection()
        val older = assistant("a", "one\n\ntwo")
        val queued = user("q").copy(isQueued = true)
        val base = listOf(older, user("u"), queued, assistant("z", "end"))
        val initial = verify(p, base, emptyMap())
        assertFalse(initial.rows.filterIsInstance<FlatChatItem.AssistantFooter>().first().hasPrecedingUser)
        val page = verify(p, listOf(user("before")) + base, emptyMap())
        assertTrue(page.rows.filterIsInstance<FlatChatItem.AssistantFooter>().first().hasPrecedingUser)
        assertSame(initial.rows.last(), page.rows.last())
        assertTrue(page.rows.filterIsInstance<FlatChatItem.UserBubble>().last().precededByUser)
        val trimmed = verify(p, listOf(queued.copy(isQueued = false), base.last()), emptyMap())
        assertFalse((trimmed.rows.first() as FlatChatItem.UserBubble).precededByUser)
        verify(p, listOf(older, callback, system, base.last()), emptyMap())
        verify(p, emptyList(), mapOf("a" to live("early")))
        val reopened = verify(p, listOf(older.copy(content = "changed", toolBlocks = emptyList())), emptyMap())
        assertEquals("changed", (reopened.rows.last() as FlatChatItem.AssistantFooter).copyText)
    }

    @Test fun `duplicate block ids reserve emitted keys including real suffixed message ids`() {
        val duplicate = assistant("a", "x").copy(toolBlocks = listOf(text("a"), text("b"), text("c")))
        val base = listOf(duplicate, assistant("a#2", "y"))
        val frame = verify(ChatRowProjection(), base, mapOf("a#2" to live("z")))
        assertEquals(4, frame.rows.filterIsInstance<FlatChatItem.AssistantMarkdownBlock>().map { it.key }.toSet().size)
    }

    @Test fun `tool replacements cancellations and follow target respect history order and unknown ids`() {
        val running = AssistantBlock("r", "tool_use", "old", ToolBlockStatus.RUNNING)
        val done = running.copy(content = "new", toolStatus = ToolBlockStatus.SUCCESS)
        val cancelled = running.copy(id = "cancel", toolStatus = ToolBlockStatus.CANCELLED)
        val base = listOf(assistant("a", "").copy(toolBlocks = listOf(running)), user("u"), assistant("b", ""))
        val window = ChatRenderWindow(base)
        val p = ChatRowProjection()
        val active = mapOf("b" to StreamingDelta("", listOf(done, cancelled), true), "a" to live("x"))
        for (stream in listOf(active, active + ("b" to live("y")), mapOf("other" to live("z")), emptyMap())) {
            val frame = verify(p, base, stream)
            val tools = collectLiveFloatingToolBlocks(base, stream)
            assertEquals(tools, window.tools(window.toolChanges(stream)))
            assertEquals(tools.isNotEmpty(), window.hasTools(stream))
            val subset = if (stream.isEmpty()) base else streamingOverlaySubset(base, stream)
            assertEquals(subset.lastIndex to (subset.lastOrNull { it.role == "assistant" } ?: base.last()), window.followTarget(stream))
            val rows = frame.rows.filterIsInstance<FlatChatItem.AssistantToolUse>()
            assertEquals(rows.map { it.block }, transcriptDetailTools(base, stream))
            if (stream == active) {
                assertTrue(rows.last().isLastCancelled)
                assertTrue(frame.rows.last() is FlatChatItem.AssistantTyping)
            }
        }
    }

    @Test fun `a warm tail tick does not walk the canonical prefix`() {
        val p = ChatRowProjection()
        val source = List(500) { if (it % 2 == 0) user("$it") else assistant("$it", "hello") }
        var prefixReads = 0
        val input = object : AbstractList<ChatMessage>() {
            override val size = source.size
            override fun get(index: Int): ChatMessage {
                if (index < size - 1) prefixReads++
                return source[index]
            }
        }
        val first = p.render(input, mapOf("499" to live("first")))
        prefixReads = 0
        val next = p.render(input, mapOf("499" to live("second")))
        assertEquals(0, prefixReads)
        assertSame(first.rows[50], next.rows[50])
        assertEquals(0, next.index["user:0"])
    }

    @Test fun `streaming markdown preserves sealed fragments through partial fences and CRLF edits`() {
        val base = listOf(assistant("a", ""))
        val p = ChatRowProjection()
        val content = "line\r\n\r\n  ```kt\r\nrow\r\n\r\nrow\n```\n\npartial\n   "
        for (i in 0..content.length) verify(p, base, mapOf("a" to live(content.take(i))))
        val before = verify(p, base, mapOf("a" to live(content)))
        val after = verify(p, base, mapOf("a" to live(content + "more")))
        fun parts(frame: ChatRowSnapshot) = frame.rows.filterIsInstance<FlatChatItem.AssistantMarkdownBlock>()
        assertSame(parts(before).first().rawText, parts(after).first().rawText)
        assertEquals(listOf("line", "  ```kt\nrow\n\nrow\n```", "partial\n   more"), parts(after).map { it.rawText })
        val correction = verify(p, base, mapOf("a" to live(content.replace("line", "edit"))))
        assertEquals("edit", parts(correction).first().rawText)
        verify(p, base, mapOf("a" to live("short")))
    }

    @Test fun `same ids in independent projections cannot share rows or tool state`() {
        val first = ChatRowProjection()
        val second = ChatRowProjection()
        val base = listOf(user("u"), assistant("a", ""))
        val old = verify(first, base, mapOf("a" to live("left")))
        val other = verify(second, base, mapOf("a" to live("else")))
        assertFalse(other.frozenReused)
        assertNotEquals(old.rows, other.rows)
        val window = ChatRenderWindow(base)
        val running = AssistantBlock("tool", "tool_use", "one", ToolBlockStatus.RUNNING)
        fun show(block: AssistantBlock) = window.tools(window.toolChanges(mapOf("a" to StreamingDelta("", listOf(block), false))))
        assertEquals(listOf(running), show(running))
        assertEquals("two", show(running.copy(content = "two")).single().content)
        assertEquals(ToolBlockStatus.SUCCESS, show(running.copy(toolStatus = ToolBlockStatus.SUCCESS)).single().toolStatus)
        assertTrue(window.tools(window.toolChanges(emptyMap())).isEmpty())
    }

    @Test fun `tool page follows the same call across prepend removal and status replacement`() {
        val a = AssistantBlock("a", "tool_use", toolStatus = ToolBlockStatus.RUNNING)
        val b = a.copy(id = "b")
        val c = a.copy(id = "c")
        val page = listOf(a, b).pageAt(1)!!
        assertEquals(2, page.resolve(listOf(c, a, b.copy(toolStatus = ToolBlockStatus.SUCCESS))))
        assertEquals(0, page.resolve(listOf(b, c)))
        assertEquals(-1, page.resolve(listOf(a, c)))
        assertEquals(1, page.resolve(listOf(b, b)))
    }

    @Test fun `stable markdown keys survive appends and shrinking removes stale index entries`() {
        val p = ChatRowProjection()
        val base = listOf(user("u"), assistant("a", ""))
        val a = verify(p, base, mapOf("a" to live("one\n\ntwo")))
        val b = verify(p, base, mapOf("a" to live("one\n\ntwo!")))
        assertSame(a.rows.last().key, b.rows.last().key)
        val c = verify(p, base, mapOf("a" to live("only")))
        assertFalse(a.rows.last().key in c.index)
        assertTrue(a.rows.last().key in a.index)
        verify(p, base, mapOf("a" to live("only").copy(isAwaitingModelResponse = true)))
        verify(p, base, mapOf("a" to live("only\n\nmore")))
    }

    @Test fun `single and simultaneous tool inserts or removals keep both neighbors intact`() {
        fun tool(id: String) = AssistantBlock(id, "tool_use", toolStatus = ToolBlockStatus.RUNNING)
        val base = (1..4).map { assistant("$it", "").copy(toolBlocks = listOf(tool("t$it"))) }
        val window = ChatRenderWindow(base)
        val add = StreamingDelta("", listOf(tool("x"), tool("y")), false)
        val remove = live("replaced")
        for (deltas in listOf(mapOf("2" to add), mapOf("2" to remove), mapOf("4" to add, "1" to remove))) {
            val actual = window.tools(window.toolChanges(deltas))
            assertEquals(collectLiveFloatingToolBlocks(base, deltas), actual)
            assertEquals(actual.last(), actual[actual.lastIndex])
        }
    }
}
