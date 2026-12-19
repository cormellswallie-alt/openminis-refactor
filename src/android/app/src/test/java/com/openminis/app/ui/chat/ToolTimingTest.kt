package com.openminis.app.ui.chat

import com.openminis.app.tools.ToolClock
import com.openminis.app.tools.ToolTiming
import com.openminis.app.data.db.MessageEntity
import com.openminis.app.data.model.AgentContentPart
import org.json.JSONObject
import org.junit.Test
import org.junit.Assert.*
import java.io.File

class ToolTimingTest {
    @Test fun measuredExecutionExcludesStreamTailAndAdmissionWait() {
        var now = 0L
        val c = ToolClock { now }
        now += 300
        c.received()
        c.eligible()
        now += 3
        c.begin()
        now += 150
        c.queued(150)
        now += 17
        c.end()
        now = 1300
        assertEquals(ToolTiming(300,0,153,17,830,1300,0,0,"local"), c.snapshot())
    }
    @Test fun timingsSurviveHistoryButAreNotToolArguments() {
        val timing=ToolTiming(100, 200, 3, 55, 10, 368, 5, 0, "host")
        val block=AssistantBlock(id="id1",kind="tool_use",toolName="file_search",timing=timing)
        val part=AgentContentPart.ToolUse(id="id1",name="file_search",input=JSONObject())
        val payload=ChatPayloadCodec.buildAssistantPartsJson(listOf(part),mapOf(block.id to block))
        val row=MessageEntity(id="a",sessionId="s",role="assistant",partsJson=payload,createdAt=1,sortOrder=1)
        val restored=ChatMessageMapper.toChatMessages(listOf(row),File(".")).single().toolBlocks.single()
        assertEquals(timing,restored.timing)
        assertEquals(55L,restored.durationMs)
        assertEquals("{}",restored.toolArgs)
        assertEquals("55 ms",formatToolDuration(55))
        assertNull(ToolTiming.decode(org.json.JSONArray("[1,2]")))
    }
}
