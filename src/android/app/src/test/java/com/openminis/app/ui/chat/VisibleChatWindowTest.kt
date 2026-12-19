package com.openminis.app.ui.chat

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class VisibleChatWindowTest {
    private fun message(i: Int, bridge: Boolean = false) = ChatMessage(
        id = "a$i", role = "assistant", content = if (bridge) ChatMessage.INTERNAL_BRIDGE_TEXT else "body$i",
    )

    @Test fun `tail and pagination match the fully filtered history across window boundaries`() {
        val rows = List(1200) { message(it, it % 9 == 0) }
        for (n in listOf(0, 1, 50, 300, 301, 337, 338, 339, 589, 1200)) {
            val raw = rows.take(n)
            for (cap in listOf(0, 1, 199, 200, 300, 400, 500, 1200)) {
                val expected = raw.filterNot { it.isInternalBridge }
                val older = expected.size > 300 && expected.size > cap
                val window = visibleChatWindow(raw, cap)
                assertEquals(if (older) expected.takeLast(cap) else expected, window.messages)
                assertEquals(older, window.hasOlder)
            }
        }
    }

    @Test fun `long histories read a bounded tail and never expose a sublist`() {
        var accesses = 0
        val large = object : AbstractList<ChatMessage>() {
            override val size = 1_000_000
            override fun get(index: Int): ChatMessage { accesses++; return message(index) }
        }
        val result = visibleChatWindow(large, 200)
        assertEquals(301, accesses)
        assertEquals("a999800", result.messages.first().id)
        assertEquals("a999999", result.messages.last().id)
        val rows = MutableList(500) { message(it) }
        val window = visibleChatWindow(rows, 200)
        rows.clear()
        assertEquals(200, window.messages.size)
        assertEquals(message(300), window.messages.first())
    }

    @Test fun `stop or error uses the newest pending snapshot and preserves early tool completion`() = runTest {
        for (all in listOf(true, false)) {
            val messages = MutableStateFlow(listOf(message(1), message(2)))
            val store = StreamProjectionStore(this, nowMs = { 10L }, delegateJobAliveCheck = { true })
            val tool = AssistantBlock(id = "t", kind = "tool_use", toolStatus = ToolBlockStatus.PENDING, startTimeMs = 2)
            val done = tool.copy(content = "ready", toolStatus = ToolBlockStatus.SUCCESS)
            fun send(id: String, content: String) = store.updateAssistantMessage(id, content, true, listOf(tool), messages = messages)
            send("a2", "A")
            send("a2", "AB")
            send("a2", "ABC")
            assertEquals("A", store.streamingById.value["a2"]?.content)
            assertEquals("ABC", store.effectiveContent("a2", messages.value))
            store.updateEarlyResult("a2", done)
            if (all) store.flushAllDeltas(messages) else store.flushDelta("a2", messages)
            testScheduler.advanceUntilIdle()
            assertEquals("ABC", messages.value.last().content)
            assertEquals(done, messages.value.last().toolBlocks.single())
            assertTrue(store.streamingById.value.isEmpty())
        }
    }

    @Test fun `cleared overlays cannot republish into a later run`() = runTest {
        val messages = MutableStateFlow(listOf(message(1)))
        val store = StreamProjectionStore(this, nowMs = { 10L }, delegateJobAliveCheck = { true })
        fun send(body: String) = store.updateAssistantMessage("a1", body, true, emptyList(), messages = messages)
        send("old")
        send("old delayed")
        testScheduler.runCurrent()
        store.clearAllOverlays()
        send("new")
        testScheduler.advanceUntilIdle()
        assertEquals("new", store.effectiveContent("a1", messages.value))
        store.clearAllOverlays()
    }
}
