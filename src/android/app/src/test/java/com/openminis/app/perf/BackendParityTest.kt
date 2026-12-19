package com.openminis.app.perf

import com.openminis.app.data.db.MessageEntity
import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.sandbox.BoundedHeadTailBuffer
import com.openminis.app.sandbox.FreshProcessShell
import com.openminis.app.sandbox.TerminalSanitizer
import com.openminis.app.tools.FileSearchTool
import com.openminis.app.tools.RepoMapTool
import com.openminis.app.ui.chat.ChatMessageMapper
import com.openminis.app.ui.chat.ChatPayloadCodec
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.random.Random

class BackendParityTest {
    @get:Rule val temp = TemporaryFolder()
    private val rng = Random(846)

    @Test fun headAndTailWrapAtAllChunkBoundaries() {
        for (cap in listOf(2, 4, 6, 32, 66, 1000)) {
            val bounded = BoundedHeadTailBuffer(cap)
            val expected = StringBuilder()
            repeat(160) { i ->
                val text = if (i % 5 == 0) "中" else "A差\n🐱$i".repeat(rng.nextInt(35))
                when (i % 5) {
                    0 -> bounded.append(text.first())
                    1 -> bounded.append((text + "ignored").toCharArray(), text.length)
                    else -> bounded.append(text)
                }
                expected.append(text)
                assertEquals(TerminalSanitizer.truncateIfNeeded(expected.toString(), cap), bounded.toString())
                assertEquals(expected.lastOrNull(), bounded.lastCharOrNull())
            }
        }
    }

    @Test fun charArrayFeedMatchesStringFeedAcrossSurrogatesAndEmptyLines() {
        val text = "hello中文🐱\n\r\n\nend\rX\n".repeat(100) + "last"
        val a = StringBuilder(); val b = StringBuilder()
        val x = mutableListOf<String>(); val y = mutableListOf<String>()
        for (part in text.chunked(3)) {
            FreshProcessShell.feedLinesInto(a, part) { x.add(it) }
            FreshProcessShell.feedLinesInto(b, (part+"noise").toCharArray(), part.length) { y.add(it) }
        }
        assertEquals(x,y)
        assertEquals(a.toString(), b.toString())
    }

    @Test fun snapshotsPreserveAllLineEndingsAndEmptyLines() {
        repeat(120) {
            val text = List(rng.nextInt(190)) { listOf("\n", "\r\n", "\r", "数据", "🌟", "").random(rng) }.joinToString("")
            for (n in listOf(1, 2, 30, 80)) {
                assertEquals(text.lines().takeLast(n).joinToString("\n"), ChatPayloadCodec.snapshotTail(text,n))
            }
        }
    }

    @Test fun persistedToolJsonRoundTripsAndPartialTitleIgnoresLargeSuffix() {
        val body = "\r\n\"Slash \\ 测试🌟\t\u0000\n".repeat(1600)
        val result = AgentContentPart.ToolResult(id="t", name="tool", content=body, isError=true)
        val raw = ChatPayloadCodec.buildToolResultsPartsJson(listOf(result))
        val value = JSONArray(raw).getJSONObject(0).getJSONObject("value")
        assertEquals(body, value.getString("output"))
        assertFalse(value.getBoolean("success"))
        assertEquals(body.lines().takeLast(30).joinToString("\n"), value.getJSONObject("snapshot").getString("text"))
        assertEquals("test\"name",ChatPayloadCodec.extractPartialStringValue("title", """{"title": "test\"name", "x": """ + body))
        assertEquals("abc\\",ChatPayloadCodec.extractPartialStringValue("title", "\"title\":\"abc\\"))
    }

    @Test fun longHistoryMergesInOrderAndLastMetadataWins() {
        val rows = List(1500) { i ->
            MessageEntity(id="m$i",sessionId="s",role="assistant",partsJson=ChatPayloadCodec.singleTextPartsJson("text$i"),
                createdAt=i.toLong(),sortOrder=i,modelId=if (i==5) "model" else null)
        }
        val merged = ChatMessageMapper.toChatMessages(rows,temp.root).single()
        assertEquals(rows.map { it.id }, merged.sourceDbIds)
        assertEquals(rows.indices.joinToString("\n\n") { "text$it" }, merged.content)
        assertEquals("m1499",merged.id)
        assertEquals("model",merged.modelId)
        assertEquals(rows.size, merged.toolBlocks.size)
    }

    @Test fun symbolsAndSearchKeepLineNumbersAndIgnoreBinary() {
        val file = File(temp.root, "Test.kt")
        file.writeText("// class Hidden\rclass Alpha {\r\n fun doThings() {\n}\n")
        File(temp.root, "binary").writeBytes(byteArrayOf(0,65,66))
        assertEquals(listOf(2,3),RepoMapTool.extractSymbols(file.readText()).map { it.lineNumber })
        val output = FileSearchTool.searchOnDisk(temp.root,"root",pattern="class Alpha").output
        assertTrue(output, output.contains("Test.kt:2: class Alpha"))
        assertTrue(output, output.contains("skipped 1 binary/large"))
    }

    @Test fun turnSnapshotsShareTextWithoutLeakingAcrossToolsAndRetries() {
        val turn = com.openminis.app.ui.chat.TurnStreamAccumulator(1, 0)
        val blocks = mutableListOf(com.openminis.app.ui.chat.AssistantBlock(id="a", kind="text", content=""))
        turn.textBlockStart = 0
        turn.turnTextBlockIdx = 0
        turn.appendText("before")
        turn.materializeActiveTextBlock(blocks, true)
        assertEquals("before", blocks[0].content)
        turn.textBlockStart = turn.textLength
        blocks.add(blocks.first().copy(id="b"))
        turn.appendText("after🌍")
        turn.materializeActiveTextBlock(blocks, false)
        assertEquals("after🌍", blocks.last().content)
        assertEquals("prefixbeforeafter🌍", turn.withPrefix("prefix"))
        turn.resetForRetry()
        assertFalse(turn.pendingText)
        assertEquals("prefix", turn.withPrefix("prefix"))
        assertEquals(-1, turn.textBlockStart)
    }

    @Test fun orderCursorDoesNotLoseTiesOrRevisitEarlierGroups() = kotlinx.coroutines.runBlocking {
        val rows = List(750) { i -> MessageEntity(
            id="m$i", sessionId="s", role="user", partsJson="[]", createdAt=1L,
            sortOrder=when { i < 21 -> Int.MIN_VALUE; i < 500 -> -10; i < 749 -> i/4; else -> Int.MAX_VALUE },
        ) }
        val type = com.openminis.app.data.db.ChatDao::class.java
        val dao = java.lang.reflect.Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            when (method.name) {
                "loadMessagesPage" -> rows.drop(args[1] as Int).take(args[2] as Int)
                "loadMessagesFromOrder" -> rows.filter { it.sortOrder >= (args[1] as Int) }.drop(args[2] as Int).take(args[3] as Int)
                else -> error(method.name)
            }
        } as com.openminis.app.data.db.ChatDao
        for (size in listOf(1, 17, 64, 200, 750)) {
            val cursor = com.openminis.app.data.db.MessagePageCursor("s")
            val result = ArrayList<MessageEntity>()
            repeat(rows.size / size + 2) { result.addAll(cursor.next(dao, size)) }
            assertEquals(rows, result)
        }
    }

    @Test fun bothSearchPathsMatchWholeLinesAndClipAt300() {
        for (padding in listOf(1, 70000)) {
            val file = temp.newFile()
            file.writeText("x".repeat(padding) + "\r\nneedle\r\n\n" + "t".repeat(301) + "\n")
            val output = FileSearchTool.searchOnDisk(file,"file",pattern="^needle$|^t+$|^$").output
            assertTrue(output, output.contains("3 matches across 1 file"))
            assertTrue(output, output.endsWith("file:2: needle\nfile:3: \nfile:4: " + "t".repeat(300) + "…"))
        }
    }

    @Test fun regexPrefilterCannotHideAlternativesQuantifiersAndInlineFlags() {
        val file = temp.newFile().apply { writeText("abc\nxyz\nFOO\nabc9\n") }
        for (regex in listOf("abcd?", "abcd*", "abcd{0,1}", "nomatch|xyz", "(?i)foo", "abc\\d+")) {
            val output = FileSearchTool.searchOnDisk(file,"file",pattern=regex).output
            val expected = file.readLines().mapIndexedNotNull { i, line ->
                if (Regex(regex).containsMatchIn(line)) "file:${i+1}: $line" else null
            }
            assertEquals(regex, expected, output.lines().drop(1))
        }
        assertNull(FileSearchTool.requiredSubstring("FOO",true,true))
    }
}
