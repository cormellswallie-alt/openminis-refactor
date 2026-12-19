package com.openminis.app.ui.chat

import com.openminis.app.data.model.*
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class LongConversationContinuityTest {
    @Test fun splitPreservesExistingMemoryAndRejectsBlankSegment() = runBlocking {
        val prompts = mutableListOf<String>()
        val history = List(8) { LLMMessage(LLMMessage.Role.USER, "turn$it") }
        val summary = CompactionSummary.summarize(history, "saved-fact", AtomicInteger(), { _, _ -> }) { prompt ->
            prompts.add(prompt)
            if (prompts.size == 1) throw LLMError.ProviderError("context_length_exceeded", httpStatus = 400)
            if (prompts.size == 2) "summary-A" else "summary-B"
        }
        assertEquals("summary-A\n\nsummary-B",summary)
        assertTrue(prompts[1].contains("saved-fact"))
        assertFalse(prompts[2].contains("saved-fact"))
        val empty = runCatching { CompactionSummary.summarize(history, "keep", AtomicInteger(), { _, _ -> }) { "   " } }
        assertTrue(empty.isFailure)
    }

    @Test fun transcriptDoesNotRepeatTextAndKeepsTail() {
        val text = "start" + "汉字".repeat(300) + "final-error"
        val msg = LLMMessage(LLMMessage.Role.ASSISTANT, text, contentParts=listOf(AgentContentPart.Text(text)))
        val frame = CompactionSummary.transcript(listOf(msg))
        assertEquals(1, Regex("start").findAll(frame).count())
        assertTrue(frame.contains("final-error"))
    }
}
